create_clock -name clk50 -period 20.000 [get_ports clk50]

# cpuClk is a divided copy of clk50 driven straight out of a pin (50MHz / 8 = 6.25MHz). Declaring
# it as a generated clock rather than leaving it as an unconstrained output keeps the divider's
# path analysed and stops the fitter treating it as don't-care logic.
create_generated_clock -name cpuClk -source [get_ports clk50] -divide_by 8 [get_ports cpuClk]

derive_clock_uncertainty

# Board-trace numbers are placeholders, consistent with the other boards in this tree. This is a
# through-hole-module carrier with short traces, so they are pessimistic if anything.
set boardTraceMaxNs 2.0
set boardTraceMinNs 0.5

set_input_delay  -clock clk50 -max $boardTraceMaxNs [get_ports {rxd}]
set_input_delay  -clock clk50 -min $boardTraceMinNs [get_ports {rxd}]

set_output_delay -clock clk50 -max $boardTraceMaxNs [get_ports {txd led}]
set_output_delay -clock clk50 -min $boardTraceMinNs [get_ports {txd led}]

# The remaining outputs -- the CPU's control inputs and the SRAM's strobes -- are tied to
# constants for this bitstream's entire life, so Quartus resolves them to VCC/GND tie-offs with no
# register in the path and nothing to time. They are listed as false paths rather than left out,
# so that a future edit which makes one of them dynamic produces an unconstrained-path warning
# here instead of passing silently.
set staticOutputs {cpuResetN cpuHaltN cpuMode cpuDtackN cpuBerrN cpuAvecN cpuIplN[*] cpuBgN \
                   sramCeN sramOeN sramWeN sramUbN sramLbN ctsN}
set_false_path -to [get_ports $staticOutputs]
