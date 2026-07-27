package glue.boards

import glue.sim._
import spinal.core.sim._

import java.io.File
import java.nio.file.Files
import scala.sys.process._

// Interactive demo, NOT an automated test: builds a firmware source file (defaults to
// firmware/w65c02/examples/echo.s), runs it on the simulated CPU against a real W65C02GlueTop,
// and bridges the UART pins to a pair of Linux PTYs (see UartPty/UartBridge) so a real terminal
// program can talk to it live -- type a character, see it handled by the actual firmware running
// against the actual glue logic.
//
// Run with (from the project root):
//   sbt "hdl/Test/runMain glue.boards.W65C02UartPtyDemo"              (defaults to examples/echo.s)
//   sbt "hdl/Test/runMain glue.boards.W65C02UartPtyDemo monitor.s"    (or any other firmware path,
//                                                                      resolved relative to firmware/w65c02)
// then, once it prints the "connect your terminal" path, in another shell:
//   picocom -b 115200 /tmp/w65c02-uart-term        (or: screen /tmp/w65c02-uart-term 115200)
// PuTTY also works here (Linux build): connection type "Serial", serial line
// /tmp/w65c02-uart-term, speed 115200.
//
// Runs forever (until killed with Ctrl+C) since it's waiting on a human typing, not asserting
// anything automatically -- see W65C02UartSpec/W65C02MonitorSpec for the automated tests.
object W65C02UartPtyDemo extends App {

  // `Test/runMain`'s working directory isn't the same as `testOnly`'s (hdl/, per
  // W65C02Cc65Spec) -- it's the project root instead -- so try both rather than assume one.
  private val firmwareDir: File = {
    val candidates = Seq(new File("firmware/w65c02"), new File("../firmware/w65c02"))
    candidates.map(_.getCanonicalFile).find(_.isDirectory).getOrElse(
      throw new RuntimeException(
        s"Could not locate firmware/w65c02 from cwd=${new File(".").getCanonicalPath}"))
  }
  private val oursPath    = "/tmp/w65c02-uart-fpga"
  private val theirsPath  = "/tmp/w65c02-uart-term"
  // Matches UartCtrl's actual bit period at 50MHz/115200 baud -- see W65C02GlueTop's UART
  // section and W65C02UartSpec for where this number comes from.
  private val bitPeriodNs = 54 * 8 * 20.0

  private def build(sourceRelPath: String): Array[Int] = {
    val outFile = File.createTempFile("w65c02-cc65-", ".bin")
    outFile.deleteOnExit()
    val cmd = Seq("cl65", "-t", "none", "-C", "w65c02.cfg", "--cpu", "65C02",
      "-o", outFile.getAbsolutePath, "crt0.s", sourceRelPath)
    val exitCode = Process(cmd, cwd = firmwareDir).!
    assert(exitCode == 0, s"cl65 failed building $sourceRelPath")
    Files.readAllBytes(outFile.toPath).map(_ & 0xFF)
  }

  private val sourceRelPath = if (args.nonEmpty) args(0) else "examples/echo.s"

  println(s"Building firmware/w65c02/$sourceRelPath ...")
  val image = build(sourceRelPath)
  assert(image.length == 0x8000, s"expected a full 32K ROM image, got ${image.length} bytes")

  val pty = new UartPty(oursPath, theirsPath)
  println(s"Starting PTY bridge -- connect a terminal to $theirsPath (115200 8N1), e.g.:")
  println(s"  picocom -b 115200 $theirsPath")
  println(s"  screen $theirsPath 115200")
  val (ptyIn, ptyOut) = pty.start()

  SimConfig.compile(new W65C02GlueTestHarness).doSim(seed = 1) { dut =>
    val mem = new SimMemory
    // image covers $8000-$FFFF; under the default (identity) boot mapping that's exactly
    // banks 8-15, so it can be loaded verbatim at physical offset 0x8000.
    for (i <- image.indices) mem.flash(0x8000 + i) = image(i)
    val resetVector = mem.flash(0xFFFC) | (mem.flash(0xFFFD) << 8)

    val cpu = new Cpu6502(startPc = resetVector)
    val sys = new SimSystem(dut, cpu, mem)
    sys.startClock()

    UartBridge.txToStream(dut, ptyOut, bitPeriodNs)
    UartBridge.rxFromStream(dut, ptyIn, bitPeriodNs)

    println("Running -- type in your terminal now. Ctrl+C here to stop.")
    while (true) sys.runCycle()
  }

  pty.stop()
}
