// w65c02-10m02sce144: MAX10 10M02SCE144 glue logic / MMU for a W65C02S-based
// single-board computer (SRAM + Flash, paged via a 7-bit bank register).
//
// Usage (generate Verilog for a board top):
//   sbt "hdl/runMain glue.boards.W65C02GlueTopVerilog"

lazy val hdl = (project in file("hdl"))
  .settings(
    name := "hdl",
    scalaVersion := "2.13.18",
    libraryDependencies ++= Seq(
      "com.github.spinalhdl" %% "spinalhdl-core" % "1.12.2",
      "com.github.spinalhdl" %% "spinalhdl-lib"  % "1.12.2",
      compilerPlugin("com.github.spinalhdl" %% "spinalhdl-idsl-plugin" % "1.12.2")
    ),
    libraryDependencies += "org.scalatest" %% "scalatest" % "3.2.19" % Test,
    fork := true,
    Test / fork := true,
    Test / parallelExecution := false,
    Compile / run / baseDirectory := (ThisBuild / baseDirectory).value
  )

// ---------------------------------------------------------------------------
// Build workflow: firmware -> RTL -> bitstream -> board, all driven from sbt.
//
// Why sbt and not a makefile: sbt is already a hard dependency, because it is
// what generates the Verilog, and the CoreEP4CE6 target's boot ROM is a
// *generation-time* input (Cyclone IV initialises M9K from the programming
// file). "Assemble the firmware, then generate" is therefore a real ordering
// constraint, and expressing it as a task dependency makes the wrong order
// impossible rather than merely documented. That matters here more than usual:
// the two boot ROM variants differ only by -DNOFLASH, are both exactly 1KB, and
// so a stale one is not something the generator's size check can catch.
//
//   sbt bootRomFlash              firmware/w65c02/bootloader.bin  (probes Flash)
//   sbt bootRomNoFlash            firmware/w65c02/bootloader-noflash.bin
//   sbt ufmMif                    boards/epm570t100c5/bootloader.mif
//   sbt "appImage monitor.s"      firmware/w65c02/monitor.bin  (4096 bytes)
//   sbt generateGlue              Verilog: EPM570, EPM1270 and 10M02SCE144
//   sbt generateCoreEp4ce6        boards/coreep4ce6/generated/  (needs the boot ROM)
//   sbt fitEpm570 / fitEpm1270    Quartus compile + fit/timing summary
//   sbt fitCoreEp4ce6             ditto
//   sbt programCoreEp4ce6         configure the FPGA over USB-Blaster
//   sbt generateBootstrap         Verilog for both Flash-provisioning bitstreams
//   sbt fitBootstrapCoreEp4ce6    Quartus compile of the CoreEP4CE6 bootstrap image
//   sbt provisionFlashCoreEp4ce6  load it (volatile) and write monitor.s into Flash bank 0
//   sbt configFlashCoreEp4ce6     write the CoreEP4CE6's EPCS16 so it boots standalone
//   sbt fitM68kProbe              compile the MC68SEC000 carrier's bring-up bitstream
//   sbt programM68kProbe          load it over JTAG (volatile)
//   sbt programEpm570             write the CPLD's config flash + UFM (persistent)
//   sbt programEpm1270           ditto, EPM1270T144C5
//   sbt "bringUp monitor.s"       configure, then load the image over serial
//
// Tool locations are settings rather than hardcoded, so a different Quartus
// install or serial port needs no edit:
//   sbt -DquartusBin=/opt/altera/25.1/quartus/bin fitCoreEp4ce6
//   sbt -DserialPort=/dev/ttyUSB0 "bringUp monitor.s"
// ---------------------------------------------------------------------------

import scala.sys.process._
import sbt.complete.DefaultParsers._

lazy val cl65Cmd    = settingKey[String]("cc65's cl65 driver")
lazy val quartusBin = settingKey[File]("Quartus bin/ directory")
lazy val jtagCable  = settingKey[String]("cable name for quartus_pgm")
lazy val serialPort = settingKey[String]("host tty the board's UART appears on")
lazy val epcsDevice = settingKey[String]("CoreEP4CE6 serial configuration device")

ThisBuild / cl65Cmd    := sys.props.getOrElse("cl65", sys.env.getOrElse("CL65", "cl65"))
ThisBuild / quartusBin := file(sys.props.getOrElse("quartusBin",
  sys.env.getOrElse("QUARTUS_BIN", "/opt/altera/18.1/quartus/bin")))
ThisBuild / jtagCable  := sys.props.getOrElse("jtagCable", "USB-Blaster")
ThisBuild / serialPort := sys.props.getOrElse("serialPort", "/dev/ttyACM0")
// Read back over JTAG rather than guessed: the device reports silicon ID 0x14, which is EPCS16
// (EPCS4 is 0x12; EPCS64 is 0x16, and the programmer rejects it outright on this board).
ThisBuild / epcsDevice := sys.props.getOrElse("epcsDevice", "EPCS16")

lazy val bootRomFlash       = taskKey[File]("1KB boot ROM that probes Flash (EPM570 UFM)")
lazy val bootRomNoFlash     = taskKey[File]("1KB boot ROM for a board with no Flash fitted")
lazy val ufmMif             = taskKey[Seq[File]]("bootloader.mif for each UFM-boot board")
lazy val appImage           = inputKey[File]("4096-byte application image from a firmware source")
lazy val generateGlue       = taskKey[Unit]("generate Verilog for the EPM570, EPM1270 and 10M02SCE144 from one generator object")
lazy val generateCoreEp4ce6 = taskKey[Unit]("generate Verilog for the CoreEP4CE6 test bed")
lazy val fitEpm570          = taskKey[Unit]("full Quartus compile of the EPM570T100C5 board")
lazy val fitEpm1270         = taskKey[Unit]("full Quartus compile of the EPM1270T144C5 board")
lazy val fitCoreEp4ce6      = taskKey[Unit]("full Quartus compile of the CoreEP4CE6 test bed")
lazy val programCoreEp4ce6  = taskKey[Unit]("configure the CoreEP4CE6's FPGA over JTAG")
lazy val generateBootstrap  = taskKey[Unit]("generate Verilog for both Flash-provisioning bitstreams")
lazy val fitBootstrapCoreEp4ce6 = taskKey[Unit]("full Quartus compile of the CoreEP4CE6 bootstrap bitstream")
lazy val provisionFlashCoreEp4ce6 = taskKey[Unit]("load the bootstrap bitstream (volatile) to write Flash bank 0")
lazy val configFlashCoreEp4ce6 = taskKey[Unit]("write the CoreEP4CE6's EPCS so it boots standalone")
lazy val programEpm570      = taskKey[Unit]("program the EPM570T100C5's config flash + UFM over JTAG")
lazy val programEpm1270     = taskKey[Unit]("program the EPM1270T144C5's config flash + UFM over JTAG")
lazy val generateM68kProbe  = taskKey[Unit]("generate Verilog for the MC68SEC000 carrier's bring-up bitstream")
lazy val fitM68kProbe       = taskKey[Unit]("full Quartus compile of the MC68SEC000 carrier probe")
lazy val programM68kProbe   = taskKey[Unit]("configure the MC68SEC000 carrier's FPGA with the probe over JTAG")
lazy val bringUp            = inputKey[Unit]("configure the FPGA, then load an image over serial")

// Rebuild only when a source is newer than the artifact. Deliberately simpler
// than sbt's cached-file machinery: these are single cl65 invocations taking
// milliseconds, and an obvious staleness rule is worth more here than a precise
// one.
def staleAgainst(out: File, srcs: Seq[File]): Boolean =
  !out.exists() || srcs.exists(_.lastModified() > out.lastModified())

def assemble(cl65: String, fwDir: File, cfg: String, out: File,
             defines: Seq[String], srcs: Seq[String], log: Logger): File = {
  val srcFiles = srcs.map(fwDir / _)
  if (!staleAgainst(out, srcFiles)) { log.debug(s"${out.getName} up to date"); return out }
  val cmd = Seq(cl65, "-t", "none", "-C", cfg, "--cpu", "65C02") ++
    defines.flatMap(d => Seq("-Wa", s"-D$d")) ++
    Seq("-o", out.getAbsolutePath) ++ srcs
  log.info(cmd.mkString(" "))
  val rc = Process(cmd, fwDir) ! ProcessLogger(l => log.info(l), l => log.error(l))
  if (rc != 0) sys.error(s"cl65 failed (exit $rc) building ${out.getName}")
  IO.delete((fwDir * "*.o").get())   // cl65 drops these beside the sources
  log.info(s"${out.getName}: ${out.length()} bytes")
  out
}

def quartusTool(bin: File, tool: String): String = {
  val f = bin / tool
  if (!f.exists()) sys.error(s"$f not found -- pass -DquartusBin=<path to quartus/bin>")
  f.getAbsolutePath
}

// Quartus is extremely chatty, so only the lines that say whether it worked are
// forwarded: the fitter's resource counts come from the summary file afterwards,
// and the timing numbers only ever appear on stdout.
def quartusCompile(bin: File, boardDir: File, project: String, log: Logger): Unit = {
  val interesting = Seq("Worst-case", "fully constrained", "Error", "Critical Warning")
  log.info(s"quartus_sh --flow compile $project   (in ${boardDir.getName})")
  val rc = Process(Seq(quartusTool(bin, "quartus_sh"), "--flow", "compile", project), boardDir) !
    ProcessLogger(l => if (interesting.exists(l.contains)) log.info(l.trim), l => log.error(l))
  if (rc != 0) sys.error(s"Quartus compile failed (exit $rc); see ${boardDir / "output_files"}")
  val summary = boardDir / "output_files" / s"$project.fit.summary"
  if (summary.exists())
    IO.readLines(summary)
      .filter(l => l.contains("Total logic elements") || l.contains("Total memory bits") ||
                   l.contains("Total pins") || l.contains("Family") || l.contains("Device"))
      .foreach(l => log.info(l.trim))
}

// Two different things get called "programming" here, and on a bench the
// difference matters. The Cyclone IV takes a .sof into SRAM configuration: live
// immediately, gone at power-down, so a bad image costs a power cycle. MAX II
// takes a .pof, which is a *non-volatile* write to the device's configuration
// flash and -- on these boards -- to the UFM alongside it, which is how the boot
// ROM gets in. It survives power-off and the part comes up running it, so from
// then on the board self-boots with no host attached.
def programImage(bin: File, boardDir: File, image: String, cable: String, log: Logger): Unit = {
  val img = boardDir / "output_files" / image
  if (!img.exists())
    sys.error(s"$img does not exist -- run this board's fit task first")
  log.info(s"quartus_pgm -c $cable -m JTAG -o p;${img.getName}")
  val rc = Process(Seq(quartusTool(bin, "quartus_pgm"), "-c", cable, "-m", "JTAG",
                       "-o", s"p;${img.getAbsolutePath}"), boardDir) !
    ProcessLogger(l => if (l.contains("successful") || l.contains("Error")) log.info(l.trim),
                  l => log.error(l))
  if (rc != 0) sys.error(s"quartus_pgm failed (exit $rc) -- is the USB-Blaster readable? " +
                         s"jtagconfig should list the device")
}

def programSof(bin: File, boardDir: File, cable: String, log: Logger): Unit =
  programImage(bin, boardDir, "w65c02_glue.sof", cable, log)

// Quartus ships prebuilt Serial Flash Loader images keyed by JTAG IDCODE. The EP4CE6's is
// 020F10DD -- shared with the Cyclone 10 LP 10CL006, which is why jtagconfig names both.
def sflImage(bin: File, idcode: String): File =
  bin.getParentFile / "common" / "devinfo" / "programmer" / s"sfl_enhanced_01_$idcode.sof"

def firmwareDir(base: File): File = base / "firmware" / "w65c02"

bootRomFlash := {
  val fw = firmwareDir((ThisBuild / baseDirectory).value)
  assemble(cl65Cmd.value, fw, "ufm.cfg", fw / "bootloader.bin",
           Nil, Seq("bootloader.s"), streams.value.log)
}

bootRomNoFlash := {
  val fw = firmwareDir((ThisBuild / baseDirectory).value)
  assemble(cl65Cmd.value, fw, "ufm.cfg", fw / "bootloader-noflash.bin",
           Seq("NOFLASH=1"), Seq("bootloader.s"), streams.value.log)
}

// Both MAX II boards take the same image, but each Quartus project reads bootloader.mif relative
// to its own directory, so it is generated once per board rather than shared by path.
ufmMif := {
  val base = (ThisBuild / baseDirectory).value
  val bin  = bootRomFlash.value
  val log  = streams.value.log
  Seq("epm570t100c5", "epm1270t144c5").map { board =>
    val mif = base / "boards" / board / "bootloader.mif"
    if (staleAgainst(mif, Seq(bin))) {
      val cmd = Seq("python3", (firmwareDir(base) / "bin2mif.py").getAbsolutePath,
                    bin.getAbsolutePath, mif.getAbsolutePath)
      log.info(cmd.mkString(" "))
      val rc = Process(cmd) ! ProcessLogger(l => log.info(l), l => log.error(l))
      if (rc != 0) sys.error(s"bin2mif.py failed (exit $rc) for $board")
    }
    mif
  }
}

appImage := {
  val src  = spaceDelimited("<source.s>").parsed match {
    case Seq(s) => s
    case other  => sys.error(s"usage: appImage <firmware source, e.g. monitor.s>; got $other")
  }
  val fw = firmwareDir((ThisBuild / baseDirectory).value)
  assemble(cl65Cmd.value, fw, "w65c02.cfg", fw / src.replaceAll("\\.s$", ".bin"),
           Nil, Seq("crt0.s", src), streams.value.log)
}

generateGlue := (hdl / Compile / runMain).toTask(" glue.boards.W65C02GlueTopVerilog").value

// taskDyn, not two .value calls: sbt evaluates independent dependencies in any
// order, and this generator *reads* the boot ROM off disk, so the assembly has
// to have finished first. This is the ordering the footgun lives in.
// bootRomFlash, not bootRomNoFlash: this board boots from Flash bank 0 like the real ones (see
// W65C02GlueTopCoreEp4ce6Verilog's header). Provision the bank first with
// `sbt fitBootstrapCoreEp4ce6 provisionFlashCoreEp4ce6`.
generateCoreEp4ce6 := Def.taskDyn {
  val _ = bootRomFlash.value
  (hdl / Compile / runMain).toTask(" glue.boards.W65C02GlueTopCoreEp4ce6Verilog")
}.value

// Quartus reads bootloader.mif to initialise the UFM, so the .mif is a real
// input to this compile and not just a firmware artifact.
fitEpm570 := {
  generateGlue.value
  ufmMif.value
  quartusCompile(quartusBin.value, (ThisBuild / baseDirectory).value / "boards" / "epm570t100c5",
                 "w65c02_glue", streams.value.log)
}

fitEpm1270 := {
  generateGlue.value
  ufmMif.value
  quartusCompile(quartusBin.value, (ThisBuild / baseDirectory).value / "boards" / "epm1270t144c5",
                 "w65c02_glue", streams.value.log)
}

// BootstrapTopVerilog builds firmware/w65c02/monitor.s through cl65 itself and bakes the
// resulting 4096-byte image into the bitstream's own on-chip ROM, so there is no appImage
// dependency to declare here -- the image is a *generation-time* input, exactly as the
// CoreEP4CE6 glue image's boot ROM is.
generateBootstrap := Def.taskDyn {
  (hdl / Compile / runMain).toTask(" glue.boards.BootstrapTopVerilog")
}.value

fitBootstrapCoreEp4ce6 := {
  generateBootstrap.value
  quartusCompile(quartusBin.value,
                 (ThisBuild / baseDirectory).value / "boards" / "coreep4ce6-bootstrap",
                 "bootstrap", streams.value.log)
}

// Deliberately a .sof and deliberately NOT persistent: this bitstream exists only long enough to
// erase and program Flash bank 0, after which the FPGA is reconfigured back to the normal glue
// image. Programming it into the device's configuration flash would leave a board that
// re-provisions its Flash on every power-up.
provisionFlashCoreEp4ce6 := {
  val boardDir = (ThisBuild / baseDirectory).value / "boards" / "coreep4ce6-bootstrap"
  programImage(quartusBin.value, boardDir, "bootstrap.sof", jtagCable.value, streams.value.log)
}

// Cyclone IV E is SRAM-configured: a .sof lasts until power-down. To make the board come up on
// its own it has to go into the module's EPCS serial configuration flash, which the FPGA reads in
// Active Serial mode at power-on. None of the AS pins (ASDO/nCSO/DCLK/DATA0, pins 6/8/12/13)
// clash with this design -- they stay reserved in the fit -- so no RTL or pin change is needed.
//
// The two-step is not optional and is the part worth recording. Programming a .jic writes the
// flash *through* the FPGA, which must first be configured with a Serial Flash Loader. The
// Programmer GUI does that implicitly; from the command line it does not, and
// `quartus_pgm -o "p;x.jic"` on its own fails with "Flash Loader IP not loaded on device 1".
// So load Quartus's prebuilt SFL for this IDCODE first, then program the .jic.
//
// Leaves the FPGA holding the SFL, not this design -- so the board needs a power cycle (or an
// nCONFIG pulse) to actually run what was just written, which is also what makes the result
// unambiguous: after a power cycle, whatever runs came from the EPCS.
configFlashCoreEp4ce6 := {
  val log      = streams.value.log
  val bin      = quartusBin.value
  val boardDir = (ThisBuild / baseDirectory).value / "boards" / "coreep4ce6"
  val sof      = boardDir / "output_files" / "w65c02_glue.sof"
  if (!sof.exists()) sys.error(s"$sof does not exist -- run `sbt fitCoreEp4ce6` first")
  val jic = boardDir / "output_files" / "w65c02_glue.jic"

  val dev = epcsDevice.value
  log.info(s"quartus_cpf -c -d $dev -s EP4CE6E22C8 ${sof.getName} ${jic.getName}")
  val cpf = Process(Seq(quartusTool(bin, "quartus_cpf"), "-c", "-d", dev, "-s", "EP4CE6E22C8",
                        sof.getAbsolutePath, jic.getAbsolutePath), boardDir) !
    ProcessLogger(l => if (l.contains("Error")) log.error(l.trim), l => log.error(l))
  if (cpf != 0) sys.error(s"quartus_cpf failed (exit $cpf)")

  val sfl = sflImage(bin, "020f10dd")
  if (!sfl.exists()) sys.error(s"Serial Flash Loader image not found at $sfl")
  log.info(s"loading the Serial Flash Loader (${sfl.getName}) -- required before a .jic write")
  // Not programImage: that resolves names inside a board's output_files/, and this image lives
  // in the Quartus install tree.
  val sflRc = Process(Seq(quartusTool(bin, "quartus_pgm"), "-c", jtagCable.value, "-m", "JTAG",
                          "-o", s"p;${sfl.getAbsolutePath}"), boardDir) !
    ProcessLogger(l => if (l.contains("Successfully") || l.contains("Error")) log.info(l.trim),
                  l => log.error(l))
  if (sflRc != 0) sys.error(s"loading the Serial Flash Loader failed (exit $sflRc)")

  log.info("programming + verifying the EPCS")
  val rc = Process(Seq(quartusTool(bin, "quartus_pgm"), "-c", jtagCable.value, "-m", "JTAG",
                       "-o", s"pv;${jic.getAbsolutePath}"), boardDir) !
    ProcessLogger(l => if (Seq("silicon ID", "Successfully", "Error").exists(l.contains))
                         log.info(l.trim),
                  l => log.error(l))
  if (rc != 0) sys.error(s"EPCS programming failed (exit $rc)")
  log.info("done -- POWER CYCLE the board to boot from the EPCS (the FPGA currently holds the SFL)")
}

// ---- MC68SEC000 + CoreEP4CE6 carrier (SCH_MC68SEC000-CoreEP4CE6) ----
// A bring-up bitstream, not glue logic: it holds the 68SEC000 in reset and exercises UART1 plus
// one status LED, to establish the pin map and the serial path before any 68k bus interface
// exists. Same relationship to the eventual m68k design that the bootstrap targets have to the
// W65C02 glue -- its own top-level and its own .sof. See M68kProbeTop.scala's header.
generateM68kProbe := Def.taskDyn {
  (hdl / Compile / runMain).toTask(" glue.boards.M68kProbeTopVerilog")
}.value

fitM68kProbe := {
  generateM68kProbe.value
  quartusCompile(quartusBin.value,
                 (ThisBuild / baseDirectory).value / "boards" / "coreep4ce6-m68k-probe",
                 "m68k_probe", streams.value.log)
}

programM68kProbe := {
  val boardDir = (ThisBuild / baseDirectory).value / "boards" / "coreep4ce6-m68k-probe"
  programImage(quartusBin.value, boardDir, "m68k_probe.sof", jtagCable.value, streams.value.log)
}

fitCoreEp4ce6 := {
  generateCoreEp4ce6.value
  quartusCompile(quartusBin.value, (ThisBuild / baseDirectory).value / "boards" / "coreep4ce6",
                 "w65c02_glue", streams.value.log)
}

programCoreEp4ce6 := {
  val boardDir = (ThisBuild / baseDirectory).value / "boards" / "coreep4ce6"
  if (!(boardDir / "output_files" / "w65c02_glue.sof").exists())
    sys.error("w65c02_glue.sof not found -- run `sbt fitCoreEp4ce6` first")
  programSof(quartusBin.value, boardDir, jtagCable.value, streams.value.log)
}

// Deliberately *not* dependent on the fit task. Programming a CPLD is the one
// step with a board on the end of it, and silently rebuilding first would mean a
// source edit you had forgotten about going into the part. These program what
// the last fit produced, and programImage fails loudly if there is nothing.
programEpm570 := {
  val boardDir = (ThisBuild / baseDirectory).value / "boards" / "epm570t100c5"
  programImage(quartusBin.value, boardDir, "w65c02_glue.pof", jtagCable.value, streams.value.log)
}

programEpm1270 := {
  val boardDir = (ThisBuild / baseDirectory).value / "boards" / "epm1270t144c5"
  programImage(quartusBin.value, boardDir, "w65c02_glue.pof", jtagCable.value, streams.value.log)
}

bringUp := {
  val args = spaceDelimited("<source.s> [extra loader args]").parsed
  if (args.isEmpty) sys.error("usage: bringUp <firmware source, e.g. monitor.s> [loader args]")
  val base     = (ThisBuild / baseDirectory).value
  val log      = streams.value.log
  val boardDir = base / "boards" / "coreep4ce6"
  if (!(boardDir / "output_files" / "w65c02_glue.sof").exists())
    sys.error("w65c02_glue.sof not found -- run `sbt fitCoreEp4ce6` first")
  val image = assemble(cl65Cmd.value, firmwareDir(base), "w65c02.cfg",
                       firmwareDir(base) / args.head.replaceAll("\\.s$", ".bin"),
                       Nil, Seq("crt0.s", args.head), log)

  // The loader has to be listening before the board boots: configuring the FPGA
  // is what resets the design, and 'K' follows about 35ms later -- far too
  // quickly to attach afterwards.
  val cmd = Seq("python3", (base / "tools" / "w65c02load.py").getAbsolutePath,
                image.getAbsolutePath, "-p", serialPort.value) ++ args.tail
  log.info(cmd.mkString(" "))
  val loader = Process(cmd, base).run(ProcessLogger(l => log.info(l), l => log.warn(l)))
  Thread.sleep(1500)
  programSof(quartusBin.value, boardDir, jtagCable.value, log)
  val rc = loader.exitValue()
  if (rc != 0) sys.error(s"loader failed (exit $rc)")
}
