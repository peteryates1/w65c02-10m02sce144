create_clock -name clk50 -period 20.000 [get_ports clk50]
derive_clock_uncertainty

# Simpler than w65c02_glue.sdc: there's no PageTable/window-decode chain here, and no path where
# an external input (cpuD, read during a poll/verify cycle) combinationally reaches an output
# port within the same tick -- BootstrapTop's own FSM state register is the only thing that reads
# cpuD (via `goto`, itself a registered transition), and every output (page/cpuA/cpuD/flashCeN/
# weN/oeN) is likewise driven from that same state register, one logic level deep. So plain
# single-clk50-period I/O timing analysis is the right tool here, unlike the main design's
# multicycle exceptions (which exist specifically because cpuA decodes combinationally straight
# through to cpuD in the same cycle there -- see w65c02_glue.sdc).
#
# Board-trace-delay numbers are placeholders, same caveat as w65c02_glue.sdc -- there's no PCB
# layout yet to measure real trace lengths from.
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

# As with w65c02_glue.sdc, this validates only the FPGA's own internal timing (state register to
# pin, pin to state register) -- the real ~70-120ns JEDEC bus-cycle hold times this design
# actually relies on are protocol-level, not expressible as per-clock-edge SDC constraints, and
# are instead validated by SimMemory's AC-timing enforcement in simulation (BootstrapTopSpec).

# byteIndex (the on-chip ROM's address register) only feeds cpuD along one path: programData's
# write cycle drives dataOut := currentByte (the romMem read result) straight through to cpuD,
# and holds it there for that entire driveWrite bus cycle (busCycleTicks = 6 clk50 periods,
# 120ns) -- not one. Same underlying situation w65c02_glue.sdc's own multicycle exceptions
# document for its cpuA -> cpuD decode path (a combinational chain given the whole PHI2 low phase
# to settle, not a single clk50 period), just from byteIndex here instead of an external CPU
# input port. Real Quartus timing analysis measured this path failing (-0.108ns worst-case setup
# slack at slow-85C) under the default single-period assumption before this was added; giving it
# the genuine 6-period budget it actually has clears that with real margin.
set_multicycle_path -setup -from [get_registers {*core_byteIndex*}] -to [get_ports {cpuD[*]}] 6
set_multicycle_path -hold  -from [get_registers {*core_byteIndex*}] -to [get_ports {cpuD[*]}] 5
