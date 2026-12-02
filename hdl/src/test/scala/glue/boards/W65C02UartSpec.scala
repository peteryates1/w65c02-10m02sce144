package glue.boards

import org.scalatest.funsuite.AnyFunSuite
import spinal.core.sim._

// Register-level and serial-waveform-level checks for the real UART (UartCtrl-based, replacing
// the old $0F00/$0F01 stub). Doesn't use SimSystem/Cpu6502 -- these poke the bus directly, the
// same way W65C02GlueTopSpec does, since there's no CPU-side instruction sequencing to exercise
// here, just the memory-mapped register interface and the actual bits on rxd/txd.
class W65C02UartSpec extends AnyFunSuite {

  // Matches UartCtrl's actual bit period for the simulated clock, 115200 baud, 8 samples/bit
  // (the library's default UartCtrlGenerics). SpinalHDL derives the divider from the declared
  // ClockDomain frequency as round(freq / baud / samplePerBit) - 1, and a sampling tick takes
  // (divider + 1) clkRef ticks -- see W65C02GlueTop's UART section.
  //
  // At W65C02GlueTestHarness.simRefFreq (62.5MHz, which is what SimSystem's 16ns period actually
  // runs -- see the note there): round(62_500_000 / 115200 / 8) - 1 = 67, so a bit is
  // 8 * 68 clkRef ticks. The hardware's 60MHz build gets divider 64 instead; both land within
  // 0.3% of 115200.
  private val clockPeriodNs = 16L
  private val bitPeriodNs   = 68 * 8 * clockPeriodNs.toDouble

  private def startClock(dut: W65C02GlueTestHarness, period: Long = clockPeriodNs): Unit = {
    dut.io.clkRef #= false
    fork {
      while (true) {
        sleep(period / 2)
        dut.io.clkRef #= !dut.io.clkRef.toBoolean
      }
    }
  }

  private def idle(dut: W65C02GlueTestHarness): Unit = {
    dut.io.cpuA #= 0
    dut.io.cpuRwb #= true
    dut.io.cpuSync #= false
    dut.io.cpuMlb #= true
    dut.io.cpuVpb #= false
    dut.io.busDrive #= false
    dut.io.busValue #= 0
    dut.io.rxd #= true // idle mark
    dut.io.rts #= true
  }

  // Runs one full bus access and returns what was on cpuD during it (meaningful for reads only).
  // Samples busRead WHILE the access window (PHI2 high) is still asserted, not after: for an
  // I/O-hole read the DUT only drives cpuD during that window, and reverts to undriven the
  // instant PHI2 falls -- an Analog net read back afterward comes back as 0 in Verilator, not
  // the value that was actually driven a moment earlier. (Waiting a fixed number of clkRef ticks
  // instead of aligning to PHI2's own edges doesn't reliably land inside the window either,
  // since that window is only 4-6 clkRef ticks wide and free-running relative to when this is
  // called -- this is exactly the bug that made the RX test below intermittently read back 0x00.)
  private def busAccess(dut: W65C02GlueTestHarness, addr: Int, write: Boolean, data: Int = 0): Int = {
    dut.io.cpuA #= addr
    dut.io.cpuRwb #= !write
    if (write) { dut.io.busDrive #= true; dut.io.busValue #= data } else { dut.io.busDrive #= false }

    waitUntil(dut.io.cpuPhi2.toBoolean == false) // make sure we're not already mid-window
    waitUntil(dut.io.cpuPhi2.toBoolean == true)  // the fresh access window (reflecting addr) starts now
    sleep(1) // let combinational logic settle

    val readValue = if (!write) dut.io.busRead.toInt else 0

    waitUntil(dut.io.cpuPhi2.toBoolean == false) // let the window finish before returning
    dut.io.busDrive #= false
    readValue
  }

  test("UART status defaults to RX-not-ready, TX-ready ($0F01 == 0x02)") {
    SimConfig.compile(new W65C02GlueTestHarness).doSim(seed = 1) { dut =>
      startClock(dut)
      idle(dut)
      val status = busAccess(dut, 0x0F01, write = false)
      assert(status == 0x02, f"expected TX-ready/RX-not-ready, got 0x$status%02x")
    }
  }

  test("writing $0F00 transmits the byte serially over txd at 115200 8N1") {
    SimConfig.compile(new W65C02GlueTestHarness).doSim(seed = 2) { dut =>
      startClock(dut)
      idle(dut)

      val sent = 0x55
      busAccess(dut, 0x0F00, write = true, data = sent)

      // Decode the frame off txd: idle high, start bit low, 8 data bits LSB-first, stop bit high.
      waitUntil(dut.io.txd.toBoolean == false) // start bit begins
      sleep(bitPeriodNs / 2) // land mid-bit for every subsequent sample too
      assert(!dut.io.txd.toBoolean, "start bit should read low at its center")
      var received = 0
      for (bitIdx <- 0 until 8) {
        sleep(bitPeriodNs)
        if (dut.io.txd.toBoolean) received |= (1 << bitIdx)
      }
      sleep(bitPeriodNs)
      assert(dut.io.txd.toBoolean, "stop bit should read high at its center")
      assert(received == sent, f"expected 0x$sent%02x on the wire, decoded 0x$received%02x")
    }
  }

  test("a byte bit-banged onto rxd shows up at $0F00 and sets RX-ready in $0F01") {
    SimConfig.compile(new W65C02GlueTestHarness).doSim(seed = 3) { dut =>
      startClock(dut)
      idle(dut)

      val toSend = 0xA3
      // Encode the frame onto rxd: start bit, 8 data bits LSB-first, stop bit.
      dut.io.rxd #= false
      sleep(bitPeriodNs)
      for (bitIdx <- 0 until 8) {
        dut.io.rxd #= ((toSend >> bitIdx) & 1) != 0
        sleep(bitPeriodNs)
      }
      dut.io.rxd #= true
      sleep(bitPeriodNs * 2) // stop bit + margin for the DUT to latch it into the holding register

      val status1 = busAccess(dut, 0x0F01, write = false)
      assert((status1 & 0x01) != 0, "RX-ready bit should be set")

      val data = busAccess(dut, 0x0F00, write = false)
      assert(data == toSend, f"expected 0x$toSend%02x, got 0x$data%02x")

      val status2 = busAccess(dut, 0x0F01, write = false)
      assert((status2 & 0x01) == 0, "RX-ready bit should clear after the data register is read")
    }
  }
}
