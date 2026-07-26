create_clock -name clk50 -period 20.000 [get_ports clk50]
derive_clock_uncertainty

# CPU_PHI2 and the SRAM/Flash strobes aren't separate PLL-derived clocks -- they're generated
# by counting clk50 ticks (see Phi2Gen) against a manually chosen tick budget, since the actual
# constraints come from the W65C02S/SRAM/Flash datasheets (external async devices), not from
# an FPGA-internal synchronous path Quartus STA would check for you. Nothing further to
# constrain here yet; revisit (e.g. max_delay/false_path on the cpu*/sram*/flash* ports) once
# that tick budget is validated against real numbers.
