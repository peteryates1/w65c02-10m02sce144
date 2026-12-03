create_clock -name clkRef -period 20.000 [get_ports clkRef]
derive_clock_uncertainty

# 20.000ns = 50MHz, this board's oscillator (X1, net CLK_50MHz, pin 18 = GCLK0). Four ticks of
# LOW phase are 80ns against the W65C02S's 63ns tPWL minimum, so there is more headroom here than
# the EPM570 board has at 60MHz -- at the cost of a slower CPU: 8 ticks is 160ns (6.25MHz) where
# 60MHz gives 133ns (7.5MHz). X1 is a 4-pin can, so a 60MHz part in the same footprint would
# recover that, 63.49MHz being the hard ceiling past which a fifth tick appears and PHI2 gets
# SLOWER. See Phi2Gen's header for the full tick budget.

# CPU_PHI2 and the SRAM/Flash strobes aren't separate PLL-derived clocks -- they're generated
# by counting clkRef ticks (see Phi2Gen), and the 65C02/SRAM/Flash actually reference multi-tick
# access WINDOWS (67-100ns), not single clkRef edges. That protocol-level timing budget isn't
# expressible as ordinary per-clock-edge SDC constraints, and is instead validated by
# SimMemory's AC-timing enforcement in simulation (see hdl/src/test/scala/glue/sim/).
#
# What ordinary I/O constraints below DO validate, and are the right tool for: whether the
# CPLD's OWN combinational path from a clkRef-domain register out to each pin (or from a pin
# into a clkRef-domain register) settles within a single clkRef period. Board-trace numbers are
# still placeholders (there's no PCB layout yet to measure real trace lengths from).
set boardTraceMaxNs 2.0
set boardTraceMinNs 0.5

set cpuInputs   {cpuA[*] cpuRwb cpuSync cpuMlb cpuVpb}
# No rts/cts: the MCP2221A's flow-control pins are not brought out on this board. No cpuSob
# either -- U1.36 is tied to 0V on the PCB, so the design has no such port here.
set uartInputs  {rxd}
set fpgaOutputs {cpuBe cpuPhi2 cpuResB cpuIrqB cpuNmiB \
                 sramCeN flashCeN weN oeN page[*] txd}

set_input_delay  -clock clkRef -max $boardTraceMaxNs [get_ports $cpuInputs]
set_input_delay  -clock clkRef -min $boardTraceMinNs [get_ports $cpuInputs]
set_input_delay  -clock clkRef -max $boardTraceMaxNs [get_ports $uartInputs]
set_input_delay  -clock clkRef -min $boardTraceMinNs [get_ports $uartInputs]

set_output_delay -clock clkRef -max $boardTraceMaxNs [get_ports $fpgaOutputs]
set_output_delay -clock clkRef -min $boardTraceMinNs [get_ports $fpgaOutputs]

# cpuD is a real bidirectional pin (shared CPU/SRAM/Flash data bus) -- constrain both directions.
set_input_delay  -clock clkRef -max $boardTraceMaxNs [get_ports {cpuD[*]}]
set_input_delay  -clock clkRef -min $boardTraceMinNs [get_ports {cpuD[*]}]
set_output_delay -clock clkRef -max $boardTraceMaxNs [get_ports {cpuD[*]}]
set_output_delay -clock clkRef -min $boardTraceMinNs [get_ports {cpuD[*]}]

# Every fpgaOutputs/cpuD pin is a purely combinational function of cpuA/cpuRwb/etc (this design
# has no registered I/O stage) -- there's no register between the input port and the output
# port, so plain single-clkRef-period analysis checks a 16.7ns budget for the whole decode+mux
# chain. That's overly strict: the real protocol holds cpuA/cpuRwb stable for the ENTIRE LOW
# phase (lowTicks = 4 clkRef periods, see Phi2Gen) before anything downstream needs to react,
# so this combinational path genuinely has multiple clkRef periods to settle, not one.
# Multicycle 4/3 (setup/hold) reflects that -- the conventional N/(N-1) pairing, not a
# re-derivation of a different number for hold.
set_multicycle_path -setup -from [get_ports $cpuInputs] -to [get_ports [concat $fpgaOutputs {cpuD[*]}]] 4
set_multicycle_path -hold  -from [get_ports $cpuInputs] -to [get_ports [concat $fpgaOutputs {cpuD[*]}]] 3

# cpuD's drivers are the I/O-hole mux and the boot ROM (see W65C02GlueTop) -- so besides the
# cpuA-driven decode above, reading back a stored register's own value (page-table regs for "P",
# the Flash bank-override register, UART holding registers) goes through that exact same slow-
# settling mux tree to reach cpuD, and deserves the identical relaxation: the value only needs
# to be visible to the CPU sometime during the whole access window, not within one clkRef tick.
set_multicycle_path -setup -from [get_registers *] -to [get_ports {cpuD[*]}] 4
set_multicycle_path -hold  -from [get_registers *] -to [get_ports {cpuD[*]}] 3

# Same argument again, one step further out, and REQUIRED to close 60MHz on the C5: a page-table
# write lands at the end of a HIGH phase, and the new PAGE/CE# value it produces is only needed
# by the memory when the next access window opens, a whole LOW phase later. Held to a single
# period these paths miss by -2.447ns; with the multicycle they close at +1.910ns.
#
# phi2Gen's own registers are deliberately NOT relaxed here. That path IS the strobe edge that
# opens the access window (phi2 register -> OE#/CE#, measured ~8ns), and the Flash access budget
# in Phi2Gen is built on it being fast -- relaxing it would stop Quartus reporting the one number
# that budget depends on.
#
# The boot-overlay bit is in the same group for the same reason, and once the UART divider was
# narrowed it became the critical path (overlayOn -> weN, +0.920ns) without it. It changes
# exactly once in the life of a boot -- the trampoline's write to $00ED -- and that write is
# captured at the end of a HIGH phase, so the strobes for the access it happens during are
# already resolved and the next access window is a whole LOW phase away.
set pageOutputs {page[*] sramCeN flashCeN oeN weN}
set pageSources {*pageTable* *overlayOn*}
set_multicycle_path -setup -from [get_registers $pageSources] -to [get_ports $pageOutputs] 4
set_multicycle_path -hold  -from [get_registers $pageSources] -to [get_ports $pageOutputs] 3

# The one path where the multicycle above is too LOOSE to be the real requirement. page[] must be
# stable before WE#/CE# falls, or a Flash write latches the wrong address: the CPU presents the
# address up to tADS = 40ns after PHI2 falls, and the strobe goes low lowTicks (66.7ns) plus the
# ~8ns phi2-register-to-pin delay later, leaving 34.7ns for the cpuA -> page decode. Four clkRef
# periods (66.7ns) would let the fitter use twice that -- and it does drift: the same design has
# been observed anywhere between 19.5ns and 27.4ns across fits depending on placement. Pinning it
# at 35ns keeps real margin against the protocol requirement and stops a future fit quietly
# eating it.
#
# The budget is larger here than on the EPM570 purely because the clock is slower: the strobe
# falls lowTicks (4 x 20ns = 80ns) plus ~8ns after PHI2 does, and the CPU may take tADS = 40ns to
# present the address, leaving 48ns rather than the EPM570's 34.7ns. 35ns sits above the 19.5-
# 27.4ns this decode has actually been observed to fit at, with 13ns still in hand.
set_max_delay -from [get_ports {cpuA[*]}] -to [get_ports {page[*] sramCeN flashCeN}] 35.0

# ---- the UFM's own clock domain ----
# The UFM has no clock input: it is driven by an internal oscillator, which Quartus models at
# 5.5MHz (181.818ns -- the fast end of the MAX II datasheet's 3.3-5.5MHz range) when
# osc_frequency is set to the 5MHz option. Left undeclared it shows up as "determined to be a
# clock but found without an associated clock assignment", and the design stops being fully
# constrained.
create_clock -name ufmOsc -period 181.818 \
  [get_pins -compatibility_mode {*maxii_ufm_block1|osc}]

# data_valid is the only thing crossing from that domain into clkRef, and it does so through
# BufferCC's two flip-flops (see AlteraUfmWordPort). The two oscillators have no phase
# relationship whatsoever, so there is no setup/hold relationship worth analysing between them --
# declaring them asynchronous says exactly that, rather than hiding a real path.
set_clock_groups -asynchronous -group {clkRef} -group {ufmOsc}

# The two worst hold paths in the design sit entirely inside the megafunction's auto-generated
# logic (A[8] -> maxii_ufm_block1~OBSERVABLEADDRESSREGOUT, and cntr2|safe_q[4] -> ufm_drdout),
# both ends clocked by gated derivatives of `osc` that this .sdc does not declare -- so Quartus
# pairs them against the base clock with a skew that is an artefact of the model, not of the
# silicon, and reports -18ns. They are Altera's internals, clocked by an analog oscillator whose
# real frequency is a process-dependent 3.3-5.5MHz, and nothing in this design can influence
# them. Excluded with both endpoints scoped INSIDE the megafunction, so every path of ours --
# including data_valid's crossing into clkRef, which the asynchronous clock group above covers --
# stays analysed.
set_false_path -from [get_registers {*altufm_parallel_1sp*}] \
               -to   [get_registers {*altufm_parallel_1sp*}]
