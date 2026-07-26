package glue.sim

import glue.boards.W65C02GlueTestHarness
import spinal.core.sim._

import java.io.{InputStream, OutputStream}

// Bridges the DUT's real serial pins (rxd/txd) to a byte stream (typically one end of a
// UartPty), so a real terminal program can talk to the simulated UART live. Adapted from
// SpinalHDL's own spinal.lib.com.uart.sim.UartEncoder/UartDecoder (same bit-banging algorithm:
// start bit, 8 data bits LSB-first, stop bit), generalized to read/write an arbitrary byte
// stream instead of System.in/System.out.
object UartBridge {

  /** Forks a thread that watches dut.io.txd and writes each completed byte to `out` (start bit,
    * 8 data bits LSB-first, stop bit). */
  def txToStream(dut: W65C02GlueTestHarness, out: OutputStream, bitPeriodNs: Double): Unit = fork {
    waitUntil(dut.io.txd.toBoolean == true) // wait for idle-high before looking for a start bit
    while (true) {
      waitUntil(dut.io.txd.toBoolean == false) // start bit
      sleep(bitPeriodNs / 2) // land mid-bit for every subsequent sample too
      var buffer = 0
      for (bitIdx <- 0 until 8) {
        sleep(bitPeriodNs)
        if (dut.io.txd.toBoolean) buffer |= (1 << bitIdx)
      }
      sleep(bitPeriodNs) // stop bit
      out.write(buffer)
      out.flush()
    }
  }

  /** Forks a thread that reads bytes from `in` as they become available and bit-bangs each one
    * onto dut.io.rxd (start bit, 8 data bits LSB-first, stop bit), idling high in between. */
  def rxFromStream(dut: W65C02GlueTestHarness, in: InputStream, bitPeriodNs: Double): Unit = fork {
    dut.io.rxd #= true
    while (true) {
      if (in.available() > 0) {
        val b = in.read()
        dut.io.rxd #= false
        sleep(bitPeriodNs)
        for (bitIdx <- 0 until 8) {
          dut.io.rxd #= ((b >> bitIdx) & 1) != 0
          sleep(bitPeriodNs)
        }
        dut.io.rxd #= true
        sleep(bitPeriodNs)
      } else {
        sleep(bitPeriodNs * 10) // don't busy-poll a PTY that has nothing to offer yet
      }
    }
  }
}
