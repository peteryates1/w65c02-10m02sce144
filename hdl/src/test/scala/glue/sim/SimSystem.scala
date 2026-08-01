package glue.sim

import glue.boards.W65C02GlueTestHarness
import spinal.core._
import spinal.core.sim._

// Drives a Cpu6502 model against a real W65C02GlueTop (via W65C02GlueTestHarness), one PHI2
// cycle at a time: presents the CPU's next address/R-W right as a new LOW phase starts, waits
// for the DUT's own generated PHI2 to go HIGH (the access window -- however many clk50 ticks
// that takes, fast or stretched, is entirely the DUT's call), resolves the read/write against
// SimMemory (or leaves the bus alone for the DUT to drive itself, on a read the FPGA answers
// itself -- an I/O hole or the window-15 boot ROM), then feeds the result back into the CPU
// model once PHI2 falls again.
//
// Also checks that oeN/weN come out asserted exactly when a real memory chip is selected, and
// that the DUT's own intent to drive cpuD (W65C02GlueTop.fpgaDrivesCpuD, peeked directly --
// it's tagged simPublic, not wired out as a real port) matches exactly when it should -- both
// in checkControlSignals -- measures the real elapsed simulated time (ns) a chip was actually
// selected for and hands it to SimMemory.read/write to enforce the real datasheet access time,
// and resolves chip selection through SimMemory.resolveChip so it also catches SRAM_CE#/
// FLASH_CE# both being asserted at once. This is what validates Phi2Gen's tick budget and basic
// bus safety against the real chips, not just the decode logic.
//
// Deliberately does NOT wait for cpuResB to release (the real POR counter is ~2^20 clk50 ticks,
// not worth paying in every test) -- this exercises instruction/decode/paging behavior, not the
// reset-timing sequence itself, so the model just starts driving cycles immediately.
class SimSystem(dut: W65C02GlueTestHarness, cpu: Cpu6502, mem: SimMemory) {

  // period must be the REAL clk50 period (20ns, 50MHz) -- simTime() is in real simulated ns
  // (the generated Verilog is `timescale 1ns/1ps), and SimMemory's access-time checks are only
  // meaningful if the ticks they're counted in actually correspond to real nanoseconds.
  def startClock(period: Long = 20): Unit = {
    dut.io.clk50 #= false
    fork {
      while (true) {
        sleep(period / 2)
        dut.io.clk50 #= !dut.io.clk50.toBoolean
      }
    }
  }

  private def waitPhi2Level(level: Boolean): Unit = waitUntil(dut.io.cpuPhi2.toBoolean == level)

  // Confirms oeN/weN match what the cycle we asked for actually implies, rather than trusting
  // our own cpuRwb-driven intent the way the read/write resolution below does -- so a DUT bug
  // that, say, forgot to assert oeN on a real memory read would fail a test instead of going
  // unnoticed. Doesn't check pulse width/timing, only the asserted/deasserted level.
  //
  // Also confirms the DUT's own intent to drive cpuD (W65C02GlueTop.fpgaDrivesCpuD) is
  // asserted in exactly the one case it should be -- a read with no memory chip selected, which
  // is either an I/O-hole read or a boot-ROM read -- and never otherwise. The invariant is the
  // same for both: if no chip is selected on a read, the FPGA owes the CPU the data, and if one
  // is, it must keep off the bus. This has to be a direct peek at that internal signal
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
        assert(dut.io.weN.toBoolean, "weN must stay deasserted (high): no memory chip is selected (I/O hole, or read-only window 15)")
      }
    } else {
      assert(dut.io.weN.toBoolean, "weN must stay deasserted (high) during a read cycle")
      if (memorySelected) {
        assert(!dut.io.oeN.toBoolean, "oeN must be asserted (low): a memory chip is selected for this read")
      } else {
        assert(dut.io.oeN.toBoolean, "oeN must stay deasserted (high): no memory chip is selected (I/O hole, or the boot ROM)")
      }
    }

    val dutDrivesCpuD = dut.dut.core.fpgaDrivesCpuD.toBoolean
    val expectDutDrive = !cycle.isWrite && !memorySelected
    assert(dutDrivesCpuD == expectDutDrive,
      s"DUT drive-intent for cpuD was $dutDrivesCpuD, expected $expectDutDrive " +
        "(true only for a read the FPGA answers itself: an I/O hole or the boot ROM)")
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

    // For a read the FPGA answers itself (I/O hole or boot ROM), the DUT only drives cpuD while
    // accessWindow (PHI2 high) is asserted -- sample it NOW, not after waitPhi2Level(false)
    // below, or PHI2 will have already fallen, the DUT's drive will have already released, and
    // the Analog net will have reverted to undriven (reads back as 0 in Verilator, not the
    // value that was actually driven). Discovered by W65C02UartSpec's RX test reading back
    // 0x00 instead of the byte that dbgIoHoleReadData/dbgUartRxData confirmed was latched.
    val fpgaReadValue = if (!cycle.isWrite && chip.isEmpty) dut.io.busRead.toInt else 0

    waitPhi2Level(false) // HIGH -> LOW: end of the access window
    val elapsedNs = (simTime() - highStart).toDouble
    dut.io.busDrive #= false

    var readData = 0
    chip match {
      case Some(c) =>
        val addr = mem.physAddr(dut.io.page.toInt, cycle.addr)
        if (cycle.isWrite) mem.write(c, addr, cycle.writeData, elapsedNs, highStart)
        else readData = mem.read(c, addr, elapsedNs, highStart)
      case None =>
        if (!cycle.isWrite) readData = fpgaReadValue
    }

    cpu.completeBusCycle(readData)
  }

  def run(cycles: Int): Unit = for (_ <- 0 until cycles) runCycle()
}
