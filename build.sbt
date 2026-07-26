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
