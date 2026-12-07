package glue.boards

import spinal.core._
import spinal.lib.fsm._

// A second, separate FPGA top-level (own .sof) whose only job is to provision the Flash boot
// page (bank 0, window 15's default -- see PageTable/README's Memory map) with a boot image
// that's baked into THIS bitstream's own on-chip ROM at build time -- no runtime JTAG data
// transfer protocol needed, just the ordinary "load a .sof" every JTAG tool already does. JTAG-
// load this (volatile SRAM configuration) to provision Flash, then reconfigure the FPGA back to
// the normal W65C02GlueTop image (already persistently programmed) and reset -- the W65C02 then
// boots normally via $FFFC/$FFFD, exactly as designed in the default memory map.
//
// Real hardware wrinkle this requires getting right: while this FSM drives the shared bus, the
// real W65C02 must not also be driving it. CPU_BE (bus enable) is exactly what real 6502-family
// parts provide for this -- driving it low tri-states the CPU's own address/data/RWB outputs.
// So this component's `io` is genuinely different from W65C02GlueTop's, not a mode switch on the
// same one: `cpuA` is an FPGA-driven OUTPUT here (not an input), `cpuBe`/`cpuResB` are held low
// for the component's entire lifetime, and everything the bootstrap doesn't need (cpuRwb,
// cpuSync, the UART pins, etc.) is simply omitted -- Quartus's RESERVE_ALL_UNUSED_PINS_WEAK_PULLUP
// setting (see the bootstrap .qsf) handles those safely.
//
// Sequence: erase Flash bank `targetBank` (the same 6-write JEDEC unlock+erase sequence
// monitor.s's "E" command uses -- see SimMemory's header comment for the reference -- just FSM-
// driven instead of firmware-driven, and with no page-table/override-register indirection
// needed at all, since this FSM drives `page` directly), then for every ROM byte that isn't
// already $FF (nothing to clear -- programming can only clear bits): unlock+$A0+data (4 writes),
// poll for completion (DQ7: compare against THAT byte's own bit 7, not just wait for a 1 -- see
// SimMemory's header comment for why erase's "wait for 1" check doesn't generalize to program),
// then a full-byte read-back-and-compare as a cheap extra safety net (a bad write here has no
// CPU running yet to recover from). `done`/`error` are simple status outputs -- how they
// eventually wire to an LED or test point is a real-PCB question for later.
class BootstrapTop(rom: Seq[Int], targetBank: Int = 0) extends Component {
  require(rom.nonEmpty, "rom must be non-empty")
  require(rom.length <= 4096, s"rom must fit in one 4K page, got ${rom.length} bytes")

  val io = new Bundle {
    val clk50 = in Bool() // 50MHz reference, MAX10 pin 25 (CLK0n) -- same as W65C02GlueTop

    // ---- 65C02 bus (U1) -- cpuA is an OUTPUT here, unlike W65C02GlueTop (see header) ----
    val cpuA    = out Bits (16 bits)          // CPU_A0-15 (FPGA-driven; only A0-11 matter here)
    val cpuD    = inout(Analog(Bits(8 bits))) // CPU_D0-7, shared with SRAM/Flash
    val cpuBe   = out Bool()                  // CPU_BE   -- held low: tri-states the real CPU
    val cpuResB = out Bool()                  // CPU_RESB -- held low: holds the real CPU in reset

    // ---- SRAM (U3) / Flash (U4) control ----
    val sramCeN  = out Bool() // SRAM_CE# -- always deasserted, bootstrap never touches SRAM
    val flashCeN = out Bool() // FLASH_CE#
    val weN      = out Bool() // WE#
    val oeN      = out Bool() // OE#
    val page     = out Bits (7 bits) // PAGE0-6 -- driven directly by the FSM, no page table here

    // ---- status ----
    val done  = out Bool() // provisioning completed successfully; stays asserted
    val error = out Bool() // a programmed byte failed its read-back verify; stays asserted
  }
  noIoPrefix()

  val coreClock = ClockDomain(
    clock     = io.clk50,
    config    = ClockDomainConfig(clockEdge = RISING, resetKind = BOOT),
    frequency = ClockDomain.FixedFrequency(50 MHz)
  )

  val core = new ClockingArea(coreClock) {
    io.cpuBe   := False
    io.cpuResB := False
    io.sramCeN := True

    // Physical Flash addresses (not CPU addresses) for the JEDEC unlock sequence -- see
    // SimMemory's header comment. Bank 5 offset $555, bank 2 offset $AAA.
    val unlockBank1 = 5
    val unlockAddr1 = 0x555
    val unlockBank2 = 2
    val unlockAddr2 = 0xAAA

    // The boot image itself, baked into on-chip BRAM at elaboration time -- no runtime JTAG
    // data transfer needed (see class header).
    val romMem = Mem(Bits(8 bits), rom.length) init (rom.map(v => B(v & 0xFF, 8 bits)))
    val byteIndex = Reg(UInt(log2Up(rom.length) bits)) init 0
    val currentByte = romMem.readAsync(byteIndex)
    val isLastByte = byteIndex === U(rom.length - 1, byteIndex.getWidth bits)

    // Every bus cycle (unlock/command/data write, or poll/verify read) is held for this many
    // clk50 ticks -- matches Phi2Gen's highTicksSlow (120ns), the same datasheet-derived margin
    // that already comfortably covers the SST39VF040's real access/cycle time.
    val busCycleTicks = 6
    // WE# must pulse ONCE PER WRITE CYCLE rather than stay low across consecutive ones. The chip
    // latches the address on WE#'s falling edge and the data on its rising edge (DS20005022
    // Figure 8 and the TWP/TWPH specs), and its own Data#-Polling description counts command
    // bytes by "the rising edge of the fourth/sixth WE# pulse" -- so a WE# held low across the
    // erase sequence's six back-to-back writes is ONE write as far as the chip is concerned, and
    // the whole command sequence is silently discarded.
    //
    // Found on real silicon (a blank SST39SF040 that stayed blank), NOT in simulation: the
    // cycle-level test bench synthesizes one SimMemory.write per bus cycle it detects, so six
    // logical writes and one long WE# assertion are indistinguishable to it. BootstrapTopSpec now
    // also watches the physical waveform, which is what would have caught this.
    //
    // At 20ns a tick: WE# low for ticks 1-4 (80ns, against TWP's 40ns minimum) and high for tick
    // 5 plus the next cycle's tick 0 (40ns, against TWPH's 30ns). Address and data are held
    // stable across the entire cycle, so TAS (0ns), TAH (30ns), TDS (40ns) and TDH (0ns) all have
    // the full 120ns to play with. Tick 0 doubles as address setup before the strobe falls.
    val weStrobeFirstTick = 1
    val weStrobeLastTick  = 4
    val tickCounter = Reg(UInt(log2Up(busCycleTicks) bits)) init 0
    val lastTick = tickCounter === U(busCycleTicks - 1, tickCounter.getWidth bits)
    // Consecutive bus cycles within a single JEDEC sequence (e.g. the erase sequence's six back-
    // to-back writes) don't necessarily toggle flashCeN/weN/oeN/page/cpuA between them -- CE#
    // staying low across back-to-back command bytes is real, valid chip behavior, not a bug --
    // so a test bench can't reliably detect "a new cycle started" from those signals alone.
    // tickCounter alone isn't enough either: it's only explicitly reset to 0 when a bus-cycle
    // state hands off to the next one, so a non-bus state sandwiched in between (checkByte,
    // nextByte -- which never touch tickCounter) inherits and holds that same 0, making
    // "tickCounter === 0" stay asserted across the whole non-bus state AND the first tick of
    // the bus-cycle state that follows it -- one long multi-cycle span instead of a clean
    // one-tick pulse, silently swallowing that first real write. Gating on `!io.flashCeN` too
    // excludes exactly those non-bus states (flashCeN sits at its default True there), leaving a
    // genuine single-tick "a bus cycle's first tick is active right now" pulse in all cases.
    // Tagged simPublic (peeked directly, not wired out as a real port -- same idea as
    // W65C02GlueTop.ioHoleDrivesCpuD) purely so BootstrapTopSpec has an unambiguous edge to
    // watch for.
    val cycleStart = (tickCounter === 0 && !io.flashCeN).addTag(spinal.core.sim.SimPublic)

    // Plain combinational signals, NOT registers -- io.flashCeN (below, inside the state
    // machine) is also combinational, driven directly from the current state. If these were
    // registers instead, they'd lag flashCeN by one cycle (a register assignment only takes
    // effect on the NEXT edge), so the very first tick of every bus cycle would assert
    // flashCeN while page/cpuA/cpuD/weN/oeN still reflected the PREVIOUS cycle's stale values.
    val pageOut = Bits(7 bits)
    val addrOut = Bits(12 bits)
    val dataOut = Bits(8 bits)
    val isWrite = Bool()  // this cycle is a write: drive cpuD, hold OE# deasserted
    val weStrobe = Bool() // WE# asserted right now -- a sub-window of a write cycle, see above
    // Peeked directly by BootstrapTopSpec for write-cycle data, rather than reading it back
    // through the shared tri-state cpuD net: that net is only driven by whichever side (this
    // DUT, on a write, or the test bench standing in for Flash, on a read) is active this cycle,
    // and a poke to the test bench's own drive-enable signal doesn't force an immediate
    // combinational re-settle of the net in this cosim -- reading the DUT's own drive intent
    // directly sidesteps that arbitration entirely.
    dataOut.addTag(spinal.core.sim.SimPublic)
    // Peeked for the same reason dataOut is: now that WE# only pulses for part of a write cycle,
    // weN is no longer a valid way for a test bench to classify the cycle it has just detected
    // (at tick 0 of a write, WE# is still high). The DUT's own intent is the unambiguous signal.
    isWrite.addTag(spinal.core.sim.SimPublic)
    pageOut := 0
    addrOut := 0
    dataOut := 0
    isWrite := False
    weStrobe := False

    io.page  := pageOut
    io.cpuA  := B(0, 4 bits) ## addrOut
    io.weN   := !weStrobe
    io.oeN   := isWrite
    when(isWrite) { io.cpuD := dataOut } // undriven (Hi-Z) during reads -- Flash drives it back

    val fsm = new StateMachine {
      io.flashCeN := True // deasserted (released) only in the terminal states below
      io.done  := False
      io.error := False

      val byteAddr = byteIndex.resize(12).asBits // this byte's 12-bit offset within the page

      // Drives a write cycle (page/addr/data as given) for busCycleTicks ticks, then advances.
      def driveWrite(page: Int, addr: Bits, data: Bits, next: State): Unit = {
        io.flashCeN := False
        pageOut := B(page, 7 bits)
        addrOut := addr
        dataOut := data
        isWrite := True
        weStrobe := tickCounter >= weStrobeFirstTick && tickCounter <= weStrobeLastTick
        when(lastTick) { tickCounter := 0; goto(next) } otherwise { tickCounter := tickCounter + 1 }
      }

      // Drives a read cycle (page/addr as given) for busCycleTicks ticks; on the last tick, the
      // real (or simulated) Flash's output has had the whole hold time to settle, so io.cpuD is
      // read combinationally right there to decide what to do next.
      def driveRead(page: Int, addr: Bits)(onLastTick: => Unit): Unit = {
        io.flashCeN := False
        pageOut := B(page, 7 bits)
        addrOut := addr
        isWrite := False
        when(lastTick) { onLastTick } otherwise { tickCounter := tickCounter + 1 }
      }

      val eraseUnlock1: State = new State with EntryPoint {
        whenIsActive { driveWrite(unlockBank1, B(unlockAddr1, 12 bits), B(0xAA, 8 bits), eraseUnlock2) }
      }
      val eraseUnlock2: State = new State {
        whenIsActive { driveWrite(unlockBank2, B(unlockAddr2, 12 bits), B(0x55, 8 bits), eraseSetup) }
      }
      val eraseSetup: State = new State {
        whenIsActive { driveWrite(unlockBank1, B(unlockAddr1, 12 bits), B(0x80, 8 bits), eraseUnlock1b) }
      }
      val eraseUnlock1b: State = new State {
        whenIsActive { driveWrite(unlockBank1, B(unlockAddr1, 12 bits), B(0xAA, 8 bits), eraseUnlock2b) }
      }
      val eraseUnlock2b: State = new State {
        whenIsActive { driveWrite(unlockBank2, B(unlockAddr2, 12 bits), B(0x55, 8 bits), eraseCommand) }
      }
      val eraseCommand: State = new State {
        whenIsActive { driveWrite(targetBank, B(0, 12 bits), B(0x30, 8 bits), erasePoll) }
      }
      val erasePoll: State = new State {
        whenIsActive {
          driveRead(targetBank, B(0, 12 bits)) {
            tickCounter := 0
            when(io.cpuD(7)) { goto(checkByte) } // DQ7: erase's implicit target is all-$FF
          }
        }
      }

      // Doesn't decide on its very first active tick: currentByte comes from a 4096-entry async
      // ROM read (romMem.readAsync(byteIndex)), a genuinely deep combinational mux -- deciding
      // immediately would need it to settle within a single clk50 period (20ns), which real
      // Quartus timing analysis shows it doesn't quite make (measured -0.811ns worst-case setup
      // slack at slow-85C before this was added). Waiting busCycleTicks ticks first (same margin
      // the bus-cycle states already give the real SST39VF040) gives the on-chip ROM mux the
      // same generous settling time, comfortably clearing it -- a real fix, not a constraint
      // relaxation, since there wasn't genuine multi-cycle slack here until this was added.
      val checkByte: State = new State {
        whenIsActive {
          when(lastTick) {
            tickCounter := 0
            when(currentByte === B(0xFF, 8 bits)) { goto(nextByte) } otherwise { goto(programUnlock1) }
          } otherwise {
            tickCounter := tickCounter + 1
          }
        }
      }
      val programUnlock1: State = new State {
        whenIsActive { driveWrite(unlockBank1, B(unlockAddr1, 12 bits), B(0xAA, 8 bits), programUnlock2) }
      }
      val programUnlock2: State = new State {
        whenIsActive { driveWrite(unlockBank2, B(unlockAddr2, 12 bits), B(0x55, 8 bits), programSetup) }
      }
      val programSetup: State = new State {
        whenIsActive { driveWrite(unlockBank1, B(unlockAddr1, 12 bits), B(0xA0, 8 bits), programData) }
      }
      val programData: State = new State {
        whenIsActive { driveWrite(targetBank, byteAddr, currentByte, programPoll) }
      }
      val programPoll: State = new State {
        whenIsActive {
          driveRead(targetBank, byteAddr) {
            tickCounter := 0
            // Real DQ7 data polling: done once the read's bit 7 matches the TARGET byte's bit 7
            // -- NOT just "wait for 1" (erase's shortcut doesn't generalize to program, since the
            // target byte's own bit 7 might be 0).
            when(io.cpuD(7) === currentByte(7)) { goto(verifyRead) }
          }
        }
      }
      val verifyRead: State = new State {
        whenIsActive {
          driveRead(targetBank, byteAddr) {
            tickCounter := 0
            when(io.cpuD === currentByte) { goto(nextByte) } otherwise { goto(errorState) }
          }
        }
      }
      val nextByte: State = new State {
        whenIsActive {
          when(isLastByte) { goto(doneState) } otherwise {
            byteIndex := byteIndex + 1
            goto(checkByte)
          }
        }
      }
      val doneState: State = new State {
        whenIsActive { io.flashCeN := True; io.done := True }
      }
      val errorState: State = new State {
        whenIsActive { io.flashCeN := True; io.error := True }
      }
    }
  }
}

object BootstrapTopVerilog extends App {
  import java.io.File
  import java.nio.file.Files
  import scala.sys.process._

  private val firmwareDir: File = {
    val candidates = Seq(new File("firmware/w65c02"), new File("../firmware/w65c02"))
    candidates.map(_.getCanonicalFile).find(_.isDirectory).getOrElse(
      throw new RuntimeException(
        s"Could not locate firmware/w65c02 from cwd=${new File(".").getCanonicalPath}"))
  }

  private def build(sourceRelPath: String): Array[Int] = {
    val outFile = File.createTempFile("w65c02-cc65-", ".bin")
    outFile.deleteOnExit()
    val cmd = Seq("cl65", "-t", "none", "-C", "w65c02.cfg", "--cpu", "65C02",
      "-o", outFile.getAbsolutePath, "crt0.s", sourceRelPath)
    val exitCode = Process(cmd, cwd = firmwareDir).!
    assert(exitCode == 0, s"cl65 failed building $sourceRelPath")
    Files.readAllBytes(outFile.toPath).map(_ & 0xFF)
  }

  println("Building firmware/w65c02/monitor.s ...")
  val image = build("monitor.s")
  assert(image.length == 0x1000, s"expected a full 4K ROM image, got ${image.length} bytes")

  // Both bootstrap boards get the same RTL from the same compiled image -- the device, the pins
  // and the SDC differ, the component does not -- so one generator emits both rather than
  // duplicating the cl65 build, the same way W65C02GlueTopVerilog handles its three glue boards.
  // The CoreEP4CE6 target is the one that can actually be run: it is the only board in the tree
  // with a populated Flash socket.
  Seq("boards/10m02sce144-bootstrap/generated", "boards/coreep4ce6-bootstrap/generated")
    .foreach { dir =>
      SpinalConfig(mode = Verilog, targetDirectory = dir).generate(new BootstrapTop(image.toSeq))
    }
}
