create_clock -name clk50 -period 20.000 [get_ports clk50]
derive_clock_uncertainty

# CPU_PHI2 and the SRAM/Flash strobes aren't separate PLL-derived clocks -- they're generated
# by counting clk50 ticks (see Phi2Gen), and the 65C02/SRAM/Flash actually reference multi-tick
# access WINDOWS (80-120ns), not single clk50 edges. That protocol-level timing budget isn't
# expressible as ordinary per-clock-edge SDC constraints, and is instead validated by
# SimMemory's AC-timing enforcement in simulation (see hdl/src/test/scala/glue/sim/).
#
# What ordinary I/O constraints below DO validate, and are the right tool for: whether the
# FPGA's OWN combinational path from a clk50-domain register out to each pin (or from a pin
# into a clk50-domain register) settles within a single clk50 period. That's exactly the
# "FPGA-internal decode delay hasn't been characterized" gap flagged since Phi2Gen was written --
# this closes it, modulo the board-trace-delay numbers below being placeholders (there's no PCB
# layout yet to measure real trace lengths from).
set boardTraceMaxNs 2.0
set boardTraceMinNs 0.5

set cpuInputs   {cpuA[*] cpuRwb cpuSync cpuMlb cpuVpb}
set uartInputs  {rxd rts}
set fpgaOutputs {cpuBe cpuPhi2 cpuResB cpuRdy cpuIrqB cpuNmiB cpuSob \
                 sramCeN flashCeN weN oeN page[*] txd cts}

set_input_delay  -clock clk50 -max $boardTraceMaxNs [get_ports $cpuInputs]
set_input_delay  -clock clk50 -min $boardTraceMinNs [get_ports $cpuInputs]
set_input_delay  -clock clk50 -max $boardTraceMaxNs [get_ports $uartInputs]
set_input_delay  -clock clk50 -min $boardTraceMinNs [get_ports $uartInputs]

set_output_delay -clock clk50 -max $boardTraceMaxNs [get_ports $fpgaOutputs]
set_output_delay -clock clk50 -min $boardTraceMinNs [get_ports $fpgaOutputs]

# cpuD is a real bidirectional pin (shared CPU/SRAM/Flash data bus) -- constrain both directions.
set_input_delay  -clock clk50 -max $boardTraceMaxNs [get_ports {cpuD[*]}]
set_input_delay  -clock clk50 -min $boardTraceMinNs [get_ports {cpuD[*]}]
set_output_delay -clock clk50 -max $boardTraceMaxNs [get_ports {cpuD[*]}]
set_output_delay -clock clk50 -min $boardTraceMinNs [get_ports {cpuD[*]}]

# Every fpgaOutputs/cpuD pin is a purely combinational function of cpuA/cpuRwb/etc (this design
# has no registered I/O stage) -- there's no register between the input port and the output
# port, so plain single-clk50-period analysis checks a 20ns budget for the whole decode+mux
# chain (e.g. cpuA -> zpByte/isPageReg -> PageTable's register-array mux -> ioHoleReadData ->
# cpuD is 6 logic levels, ~16.5ns worst-case slow-85C -- and did fail at -0.532ns before this was
# added). That's overly strict: the real protocol holds cpuA/cpuRwb stable for the ENTIRE LOW
# phase (>= lowTicks = 4 clk50 periods, see Phi2Gen) before anything downstream needs to react,
# so this combinational path genuinely has multiple clk50 periods to settle, not one. Multicycle
# 4/3 (setup/hold) reflects that -- the conventional N/(N-1) pairing, not a re-derivation of a
# different number for hold.
set_multicycle_path -setup -from [get_ports $cpuInputs] -to [get_ports [concat $fpgaOutputs {cpuD[*]}]] 4
set_multicycle_path -hold  -from [get_ports $cpuInputs] -to [get_ports [concat $fpgaOutputs {cpuD[*]}]] 3

# cpuD's ONLY driver is ioHoleReadData (see W65C02GlueTop) -- so besides the cpuA-driven decode
# above, reading back a stored register's own value (page-table regs for "P", the Flash
# bank-override register, UART holding registers) goes through that exact same slow-settling mux
# tree to reach cpuD, and deserves the identical relaxation: the value only needs to be visible
# to the CPU sometime during the whole access window, not within one clk50 tick. Surfaced by
# PageTable's window-register readback path (regs_N[7] -> cpuD[7], 6 logic levels again) failing
# at -0.928ns once more windows started defaulting to the same reset pattern -- same underlying
# gap as above, just from an internal register instead of a CPU input port this time.
set_multicycle_path -setup -from [get_registers *] -to [get_ports {cpuD[*]}] 4
set_multicycle_path -hold  -from [get_registers *] -to [get_ports {cpuD[*]}] 3
