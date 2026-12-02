package glue.sim

import glue.boards.W65C02GlueTestHarness
import spinal.core._
import spinal.core.sim._

// Drives a Cpu6502 model against a real W65C02GlueTop (via W65C02GlueTestHarness), one PHI2
// cycle at a time: presents the CPU's next address/R-W right as a new LOW phase starts, waits
// for the DUT's own generated PHI2 to go HIGH (the access window -- however many clkRef ticks
// that takes, fast or stretched, is entirely the DUT's call), resolves the read/write against
// SimMemory (or leaves the bus alone for the DUT to drive itself, on an I/O-hole read), then
// feeds the result back into the CPU model once PHI2 falls again.
//
// Also checks that oeN/weN come out asserted exactly when a real memory chip is selected, and
// that the DUT's own intent to drive cpuD (W65C02GlueTop.ioHoleDrivesCpuD, peeked directly --
// it's tagged simPublic, not wired out as a real port) matches exactly when it should -- both
// in checkControlSignals -- measures the real elapsed simulated time (ns) a chip was actually
// selected for and hands it to SimMemory.read/write to enforce the real datasheet access time,
// and resolves chip selection through SimMemory.resolveChip so it also catches SRAM_CE#/
// FLASH_CE# both being asserted at once. This is what validates Phi2Gen's tick budget and basic
// bus safety against the real chips, not just the decode logic.
//
// Deliberately does NOT wait for cpuResB to release (the real POR counter is ~2^20 clkRef ticks,
// not worth paying in every test) -- this exercises instruction/decode/paging behavior, not the
// reset-timing sequence itself, so the model just starts driving cycles immediately.
class SimSystem(dut: W65C02GlueTestHarness, cpu: Cpu6502, mem: SimMemory) {

  // The period has to be real nanoseconds -- simTime() is in real simulated ns (the generated
  // Verilog is `timescale 1ns/1ps), and SimMemory's access-time checks are only meaningful if the
  // ticks they're counted in correspond to real nanoseconds.
  //
  // 16 rather than the board's actual 16.667ns (60MHz): sleep() takes whole time units, and 1ns
  // is the timescale's unit, so 16.667 isn't expressible without moving the entire simulation
  // (every sleep() in every spec, plus UartBridge's bit periods) to picoseconds. 16ns is the
  // integer period on the PESSIMISTIC side -- 62.5MHz, shorter phases than the real board gets
  // (64ns/96ns against 66.7ns/100ns) -- so SimMemory enforcing the unmodified datasheet 10ns/70ns
  // access times against these tighter windows means a pass here implies a pass at 60MHz, rather
  // than the other way round. Rounding up to 17ns would have made the sim 2% optimistic, which is
  // the one direction that can hide a real violation.
  def startClock(period: Long = 16): Unit = {
    dut.io.clkRef #= false
    fork {
      while (true) {
        sleep(period / 2)
        dut.io.clkRef #= !dut.io.clkRef.toBoolean
      }
    }
  }

  private def waitPhi2Level(level: Boolean): Unit = waitUntil(dut.io.cpuPhi2.toBoolean == level)

  // Confirms oeN/weN match what the cycle we asked for actually implies, rather than trusting
  // our own cpuRwb-driven intent the way the read/write resolution below does -- so a DUT bug
  // that, say, forgot to assert oeN on a real memory read would fail a test instead of going
  // unnoticed. Doesn't check pulse width/timing, only the asserted/deasserted level.
  //
  // Also confirms the DUT's own intent to drive cpuD (W65C02GlueTop.ioHoleDrivesCpuD) is
  // asserted in exactly the one case it should be (a read with no memory chip selected -- an
  // I/O-hole read) and never otherwise. This has to be a direct peek at that internal signal
  // (accessible because it's tagged simPublic in W65C02GlueTop, not because it's wired to a
  // port) rather than a "did the bus read back what we expected" value check: SpinalHDL's
  // Analog simulation doesn't model genuine multi-driver electrical contention (no 'x'
  // resolution), so a value-based check can silently pass even while the DUT wrongly drives the
  // bus -- see SimMemory's header comment for how that was discovered.
  private def checkControlSignals(cycle: Cpu6502#BusCycle, memorySelected: Boolean): Unit = {
    if (cycle.isWrite) {
      assert(dut.io.oeN.toBoolean, "oeN must stay deasserted (high) during a write cycle")
      if (memorySelected) {
        assert(!dut.io.weN.toBoolean, "weN must be asserted (low): a memory chip is selected for this write")
      } else {
        assert(dut.io.weN.toBoolean, "weN must stay deasserted (high): no memory chip is selected (I/O-hole write)")
      }
    } else {
      assert(dut.io.weN.toBoolean, "weN must stay deasserted (high) during a read cycle")
      if (memorySelected) {
        assert(!dut.io.oeN.toBoolean, "oeN must be asserted (low): a memory chip is selected for this read")
      } else {
        assert(dut.io.oeN.toBoolean, "oeN must stay deasserted (high): no memory chip is selected (I/O-hole read)")
      }
    }

    val dutDrivesCpuD = dut.dut.core.ioHoleDrivesCpuD.toBoolean
    val expectDutDrive = !cycle.isWrite && !memorySelected
    assert(dutDrivesCpuD == expectDutDrive,
      s"DUT drive-intent for cpuD was $dutDrivesCpuD, expected $expectDutDrive (true only for an I/O-hole read)")
  }

  /** Runs exactly one CPU_PHI2 cycle. */
  def runCycle(): Unit = {
    val cycle = cpu.nextBusCycle()
    dut.io.cpuA #= cycle.addr
    dut.io.cpuRwb #= !cycle.isWrite
    dut.io.cpuMlb #= true
    dut.io.cpuVpb #= false
    // TODO: raise cpuSync during the actual opcode-fetch cycle once the DUT does anything with it.
    dut.io.cpuSync #= false

    waitPhi2Level(true) // LOW -> HIGH: the access window (and CE#/OE#/WE#) starts here
    val highStart = simTime()
    sleep(1) // let the DUT's CE#/OE#/WE#/page settle before we act on them

    val chip = mem.resolveChip(
      sramSelected  = !dut.io.sramCeN.toBoolean,
      flashSelected = !dut.io.flashCeN.toBoolean)
    checkControlSignals(cycle, memorySelected = chip.isDefined)

    // Hold the write data (or leave the bus alone, for a read) for the rest of the window; the
    // actual read/write against SimMemory happens after we know the FULL elapsed time below.
    if (cycle.isWrite) {
      dut.io.busDrive #= true
      dut.io.busValue #= cycle.writeData
    } else {
      dut.io.busDrive #= false
    }

    // For a read the DUT answers itself, cpuD is only driven while accessWindow (PHI2 high) is
    // asserted, so it has to be sampled before PHI2 falls -- afterwards the drive has released
    // and the Analog net reads back as 0 in Verilator rather than the value that was actually
    // driven. (Discovered by W65C02UartSpec's RX test reading back 0x00 instead of the byte that
    // dbgIoHoleReadData/dbgUartRxData confirmed was correctly latched.)
    //
    // It also can't just be sampled once at the START of the window: a boot-ROM read is answered
    // microseconds later, which is the whole reason Phi2Gen holds PHI2 high for it (see
    // UfmBootRom), so an early sample catches 0 every time -- which is exactly how
    // W65C02BootSpec first failed, with the CPU fetching 0x00 from $FC00. So keep re-sampling
    // for as long as the window is open and use the last value seen while it still was. The step
    // is coarse on purpose: anything the DUT drives has been stable since at least ufmTailTicks
    // before PHI2 falls, and polling every simulated nanosecond across a multi-microsecond
    // stretched window would cost hundreds of thousands of callbacks per cycle.
    var ioHoleReadValue = 0
    while (dut.io.cpuPhi2.toBoolean) {
      if (!cycle.isWrite && chip.isEmpty) ioHoleReadValue = dut.io.busRead.toInt
      sleep(8)
    }

    val elapsedNs = (simTime() - highStart).toDouble
    dut.io.busDrive #= false

    var readData = 0
    chip match {
      case Some(c) =>
        val addr = mem.physAddr(dut.io.page.toInt, cycle.addr)
        if (cycle.isWrite) mem.write(c, addr, cycle.writeData, elapsedNs, highStart)
        else readData = mem.read(c, addr, elapsedNs, highStart)
      case None =>
        if (!cycle.isWrite) readData = ioHoleReadValue
    }

    cpu.completeBusCycle(readData)
  }

  def run(cycles: Int): Unit = for (_ <- 0 until cycles) runCycle()
}
