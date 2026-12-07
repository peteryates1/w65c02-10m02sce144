create_clock -name clk50 -period 20.000 [get_ports clk50]
derive_clock_uncertainty

# Carried over from ../10m02sce144-bootstrap/bootstrap.sdc -- the RTL is identical, only the
# device and the pins differ, so the reasoning transfers unchanged. Simpler than
# w65c02_glue.sdc: there is no PageTable/window-decode chain here, and no path where an external
# input (cpuD, read during a poll/verify cycle) combinationally reaches an output port within the
# same tick. BootstrapTop's own FSM state register is the only thing that reads cpuD (via `goto`,
# itself a registered transition), and every output (page/cpuA/cpuD/flashCeN/weN/oeN) is likewise
# driven from that same state register, one logic level deep. So plain single-clk50-period I/O
# timing analysis is the right tool, unlike the main design's multicycle exceptions.
#
# Board-trace-delay numbers are placeholders, same caveat as the glue project's SDC.
set boardTraceMaxNs 2.0
set boardTraceMinNs 0.5

set fpgaOutputs {cpuA[*] cpuBe cpuResB sramCeN flashCeN weN oeN page[*] done error}

set_output_delay -clock clk50 -max $boardTraceMaxNs [get_ports $fpgaOutputs]
set_output_delay -clock clk50 -min $boardTraceMinNs [get_ports $fpgaOutputs]

# cpuD is a real bidirectional pin (shared CPU/SRAM/Flash data bus) -- constrain both directions.
set_input_delay  -clock clk50 -max $boardTraceMaxNs [get_ports {cpuD[*]}]
set_input_delay  -clock clk50 -min $boardTraceMinNs [get_ports {cpuD[*]}]
set_output_delay -clock clk50 -max $boardTraceMaxNs [get_ports {cpuD[*]}]
set_output_delay -clock clk50 -min $boardTraceMinNs [get_ports {cpuD[*]}]

# As elsewhere, this validates only the FPGA's own internal timing (state register to pin, pin to
# state register). The real ~70-120ns JEDEC bus-cycle hold times this design relies on are
# protocol-level, not expressible as per-clock-edge SDC constraints, and are validated by
# SimMemory's AC-timing enforcement in simulation (BootstrapTopSpec).

# byteIndex (the on-chip ROM's address register) only feeds cpuD along one path: programData's
# write cycle drives dataOut := currentByte (the romMem read result) straight through to cpuD and
# holds it there for that entire driveWrite bus cycle (busCycleTicks = 6 clk50 periods, 120ns),
# not one. Without this the path is analysed against a single period and fails.
set_multicycle_path -setup -from [get_registers {*core_byteIndex*}] -to [get_ports {cpuD[*]}] 6
set_multicycle_path -hold  -from [get_registers {*core_byteIndex*}] -to [get_ports {cpuD[*]}] 5
