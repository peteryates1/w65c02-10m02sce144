# w65c02-10m02sce144

A **W65C02S6TQG-14** single-board computer glued together by a **MAX10
10M02SCE144** FPGA, written in **SpinalHDL**. The FPGA sits on the 65C02's bus
and is the only thing connected to memory: it decodes addresses, generates
chip-selects for a banked SRAM and Flash, and (eventually) the CPU clock and
reset.

Everything here is derived from
[`Netlist_w65c02-10m02sce144.enet`](Netlist_w65c02-10m02sce144.enet), which is
itself a **work in progress** -- see [Open items](#open-items) below. Revisions
of the netlist are tracked by git rather than by a date in the filename, so the
history of what changed is `git log` on that file.

The 10M02SCE144 is *not* pin-compatible with the larger MAX10 parts, so there
is a second netlist,
[`Netlist_w65c02-10m04sce144.enet`](Netlist_w65c02-10m04sce144.enet), for a
10M04SCE144 (EQFP-144) board -- identical in every component except U2, and
pin-compatible up to the 10M25. See [Boards](#boards) below.

## Hardware (from the netlist)

| Ref | Part | Role |
|-----|------|------|
| U1  | W65C02S6TQG-14 | CPU |
| U2  | MAX10 10M02SCE144 (TQFP-144) | Glue logic / MMU |
| U3  | CY7C1049GN30-10ZSXIT | 512K x8 SRAM |
| U4  | SST39VF040704ITU | 512K x8 parallel Flash |
| U5  | CH340E | USB-UART bridge |
| X1  | ECS-2333-500-BN-TR | 50MHz oscillator -> `CLK_50MHz` (output enable tied to 3V3) |
| J1  | U-F-M5SS-W-5 | USB micro-B, into the CH340E |
| CN1 | JST SM05B-SRSS | JTAG header (GND + TCK/TDI/TDO/TMS, pulled up via R3-R6) |
| H1-H4 | 16-pin 2.54mm headers | Unused FPGA IO broken out for prototyping |
| H5-H6 | 17-pin 2.54mm headers | The shared memory bus broken out (`CPU_A/D`, `PAGE`, `WE#`/`OE#`/`SRAM_CE#`/`FLASH_CE#`) |

### Bus topology

- `CPU_A0-15`, `CPU_D0-7`, and every 65C02 control line (`RWB`, `SYNC`, `MLB`,
  `VPB`, `BE`, `PHI2`, `RESB`, `RDY`, `IRQB`, `NMIB`, `SOB`) land **only on the
  FPGA** -- the CPU talks to the FPGA, not directly to memory.
- `CPU_A0-11` and `CPU_D0-7` are **also** wired straight to the SRAM (U3) and
  Flash (U4) address/data pins: the low 4K address window and the data bus are
  a shared, undecoded bus across CPU/FPGA/SRAM/Flash.
- `PAGE0-6` (FPGA outputs) land on SRAM address `A12-18` and Flash address
  `A12-18` -- a 7-bit bank register that extends the CPU's 4K low window into
  the full 512K SRAM/Flash arrays. See [Memory map](#memory-map) below for how
  the CPU controls it.
- `SRAM_CE#`, `FLASH_CE#`, `WE#`, `OE#` (FPGA outputs) are the only
  chip-select/strobe lines to SRAM/Flash -- all address decode and read/write
  sequencing happens in the FPGA.
- The CH340E USB-UART bridge connects to FPGA `RXD`/`TXD`/`RTS#`/`CTS#`
  directly, driving a real UART peripheral (see [UART](#uart) below) mapped at
  `$00EE`/`$00EF`, plus an activity LED (LED1) driven from the CH340 itself,
  not the FPGA.

## Memory map

CPU_A15-12 (the top address nibble) select one of 16 4K windows via a page
table (`PageTable.scala`):

- **Window 0** (`$0000-$0FFF`) is hardwired to `{SRAM, bank 0}` -- not a
  register, so it can never be banked away. This protects the zero page, the
  stack, and the page table's own registers (all of which live in this
  window).
- **Windows 1-15** are real 8-bit registers at `$00F1`-`$00FF` (window *N* ->
  `$00F0+N`), format `{memSel:1, bank:7}` (`memSel` 0 = SRAM / 1 = Flash,
  `bank` drives the shared `PAGE[6:0]` bus). Reset default is all-SRAM
  except one boot page: windows 1-14 -> SRAM banks 1-14, window 15 ->
  `{Flash, bank 0}` -- combined with window 0's hardwired SRAM bank 0, that's
  15 SRAM windows plus exactly one 4K Flash window at power-on, so the reset
  vector at `$FFFC/$FFFD` (physically Flash bank 0's own `$0FFC/$0FFD`)
  resolves to real Flash content before software has touched the table.
  Firmware needing more than one page of Flash maps additional windows
  itself once running -- every firmware program here (~1.2KB at most)
  currently fits comfortably within that single boot page, so none of them
  need to.
- **`$00F0`** is the Flash bank-override register: `{enable:1, bank:7}`, same
  bit shape as a normal page-table entry. Whenever enabled *and* window 1
  specifically is both the one being addressed and already Flash-selected,
  its stored bank is substituted with this register's bank on the shared
  `PAGE` bus. Scoped to window 1 only -- not any Flash-selected window --
  because firmware itself executes from Flash too (window 15, its boot
  page); a broader override would redirect the CPU's own instruction
  fetches the instant it's enabled (see [Flash management](#flash-management-ecs)
  below for why this exists and how it's used).
- **`$00EE`/`$00EF`** are UART data/status -- see [UART](#uart) below.

All of the above are "holes": decoded independently of the page table and
never passed through to SRAM (`SRAM_CE#` stays inactive for them, and the
FPGA drives `cpuD` itself on reads), so there's no bus contention between
SRAM's own output and the FPGA's registers.

### UART

A real UART (`spinal.lib.com.uart.UartCtrl`, 115200 8N1) is mapped at
`$00EE`/`$00EF`, no FIFO -- a single-byte TX/RX holding register each, so
firmware must poll status before every access, like a classic 6551/16450
rather than a buffered UART:

- **`$00EE`** (data) -- write to transmit; read to receive (clears RX-ready).
- **`$00EF`** (status, read-only) -- bit0 = RX ready, bit1 = TX ready.

`firmware/w65c02/examples/echo.s` is a minimal polling echo loop exercising
this register interface. `CTS#` reflects "our RX holding register is empty";
`RTS#` is read but not acted on yet. Both, and the CH340E's RTS#/CTS#
direction assumed for them, are unconfirmed against the schematic.

Getting `UartCtrl` wired up correctly took two real bugs found by testing
(`W65C02UartSpec`), both worth knowing about if this ever needs touching
again:

- **`UartCtrlTx.io.write.ready` is not a normal level-sensitive Stream-ready.**
  It defaults to `False` and only pulses `True` for one tick at the end of a
  byte's data phase, while the FSM actually *accepts* a new byte based on
  `valid` alone from `IDLE`. A naive "pulse valid for one tick, read `cpuD`
  combinationally" driver (mirroring how page-register writes are captured)
  let stale bus data get sampled several ticks later. Fixed with a proper
  holding register (`uartTxBusy`/`uartTxData`) that holds `payload` stable
  and `valid` asserted until `fire` confirms the byte was actually taken.
- **Reading `cpuD` (or any `Analog` net) after `PHI2` has already fallen
  reads back 0, not the last-driven value** -- `SimSystem`'s I/O-hole read
  path was sampling `busRead` *after* `waitPhi2Level(false)`, by which point
  the DUT's drive had already released and the net had reverted to
  undriven. This is a latent bug independent of UART specifically (it
  affects any I/O-hole read), just never triggered before because no
  earlier test read an I/O-hole's *value* this way. Fixed by sampling
  `busRead` while the access window is still open.

#### Testing over a real terminal

`W65C02UartPtyDemo` (not a ScalaTest test -- it runs indefinitely) builds a
firmware source (`args(0)`, default `examples/echo.s`), runs it against a
real `W65C02GlueTop`, and bridges the UART pins to a pair of Linux PTYs
(`UartPty`, via `socat`; `UartBridge` bit-bangs real serial timing between
the DUT's rxd/txd and the PTY's byte stream) so an actual terminal program
can talk to it live:

```
sbt "hdl/Test/runMain glue.boards.W65C02UartPtyDemo"            # examples/echo.s
sbt "hdl/Test/runMain glue.boards.W65C02UartPtyDemo monitor.s"  # or any other firmware
```

prints the path to connect a terminal to (e.g. `picocom -b 115200
/tmp/w65c02-uart-term`, `screen /tmp/w65c02-uart-term 115200`, or PuTTY's
"Serial" connection type pointing at that path, speed 115200). Verified
end-to-end both ways: writing bytes straight to that PTY path and confirming
`echo.s` sends them back correctly, and driving a full monitor command
session the same way -- see [Monitor](#monitor-v1) below.

### Clock / PHI2 generation

A 50MHz reference clock (X1) lands on **pin 25** of the 10M02SCE144 (`CLK0n`,
single-ended -- `CLK0p` is unused); on the 10M04SCE144 board the same `CLK0n`
leg is pin 26. `CPU_PHI2` is generated from it in `Phi2Gen.scala` by counting
reference-clock ticks in a two-phase cycle:

- **LOW** (fixed) -- gives the CPU time to present the new address after the
  previous falling edge before the page-table/hole decode is sampled.
- **HIGH** (variable) -- the bus access window. Its length is chosen at the
  LOW->HIGH transition from the decoded target: short for SRAM/IO-hole
  accesses, longer for Flash (its ~70ns access time vs. SRAM's 10ns).

Tick counts (`lowTicks=4`, `highTicksFast=4`, `highTicksSlow=6` -> 80ns/80ns/
120ns) are derived from real datasheet numbers: the W65C02S6TQG-14 is rated
for 8MHz at 3.3V (Table 6-3: `tCYC`>=125ns, `tPWH`>=62ns, `tPWL`>=63ns,
`tADS`<=40ns, `tDSR`>=15ns -- the `-14` in the part number is a 5V rating),
the CY7C1049GN30-10 SRAM needs <=10ns, and the SST39VF040-70 Flash needs
<=70ns. That gives an 8-tick (160ns, 6.25MHz) SRAM/IO cycle and a 10-tick
(200ns, 5MHz) Flash cycle, both comfortably inside the CPU's 125ns/8MHz
minimum. FPGA-internal decode delay and board trace delay aren't
characterized yet, so there's still margin unaccounted for either way.

## Project layout

```
build.sbt                      sbt root (mirrors the atari800-spinalhdl layout)
hdl/src/main/scala/glue/boards/ SpinalHDL board tops
hdl/src/test/scala/glue/sim/    the sim-only 6502 CPU model + memory model (see Testing)
boards/10m02sce144/             Quartus project (device: MAX10 10M02SCE144)
boards/10m04sce144/             Quartus project for the 10M04SCE144 board (see Boards below)
boards/10m02sce144-bootstrap/   Quartus project for BootstrapTop (see Bootstrap below)
firmware/w65c02/                cc65 (ca65/ld65) sources that run ON the W65C02, not the FPGA
```

## Boards

The RTL is device-independent -- what differs between boards is the `.qsf`'s
`DEVICE` line and its pin assignments, both of which come straight from that
board's netlist.

| Project | Device | Package | Netlist |
|---------|--------|---------|---------|
| `boards/10m02sce144/` | 10M02SCE144C8G | TQFP-144 | `Netlist_w65c02-10m02sce144.enet` |
| `boards/10m04sce144/` | 10M04SCE144C8G | EQFP-144 | `Netlist_w65c02-10m04sce144.enet` |

The 10M02SCE144 (TQFP-144) is **not** pin-compatible with the rest of the MAX10
family; the 10M04SCE144 (EQFP-144) is, all the way up to the 10M25. So the
10M04 board is the one to build on if there's any chance of wanting a bigger
part later -- retargeting it to a 10M08/10M16/10M25 is a one-line `DEVICE`
change with the pin assignments untouched, whereas moving off the 10M02 means
respinning the PCB.

Every component except U2 is identical between the two netlists, so
`boards/10m04sce144/w65c02_glue.qsf` reuses `../10m02sce144/`'s generated
Verilog and `.sdc` directly rather than duplicating them -- only the pin
locations are its own.

It has been compiled for real (Quartus Prime Lite 25.1): 0 errors, 448/4032 LEs
(11%), 236 registers, 51/101 pins (50%), and it closes timing with positive
slack in every corner (worst setup +0.742ns slow-85C, worst hold +0.151ns
fast-0C). Note that's a much thinner setup margin than the 10M02 fit's +4.862ns
on the same RTL and the same `.sdc` -- different device, different routing --
so it's the number to watch if the combinational decode chain grows.

`boards/10m04sce144/mapping.ods` is the working spreadsheet the pin assignments
were derived from.

## Building

```
sbt "hdl/runMain glue.boards.W65C02GlueTopVerilog"
```

generates `boards/10m02sce144/generated/W65C02GlueTop.v`, referenced by
`boards/10m02sce144/w65c02_glue.qsf`. Open that `.qsf` in Quartus Prime Lite (or
run `quartus_sh --flow compile w65c02_glue` from `boards/10m02sce144/`) to fit
and generate a `.pof`/`.sof`.

This has actually been run (Quartus Prime Lite 25.1): 0 errors, fits at 444/
2304 LEs (19%), 236 registers, 51/101 pins (50%), all pin assignments legal
(these are the current, post-UART, post-Flash-management, post-default-map
numbers -- an earlier revision of this doc cited a stale 282 LEs/145
registers figure measured before the UART peripheral existed, and never
updated after).
`w65c02_glue.sdc` constrains `clk50` plus `set_input_delay`/`set_output_delay`
on every other port (board-trace-delay numbers are placeholders -- there's no
PCB layout yet to measure real trace lengths from), so the design is now
*fully* constrained and closes with positive slack in every corner (worst
setup +4.862ns slow-85C, worst hold +0.153ns fast-0C). Getting there
surfaced two real multicycle-path gaps, both the same underlying issue from
two different sources:

- Every FPGA output here is a purely combinational function of
  `cpuA`/`cpuRwb` (no registered I/O stage), so plain single-clk50-period
  analysis was checking a 20ns budget against the `cpuA` -> `PageTable`
  register-array mux -> `cpuD` decode chain (6 logic levels, ~16.5ns
  worst-case) -- and failed at -0.532ns before a `set_multicycle_path`
  (4 setup / 3 hold) was added reflecting that this path actually has the
  entire LOW phase (>= 4 clk50 periods) to settle, not one.
- That constraint only covered paths starting from CPU input ports, though
  -- reading back a stored register's own value (e.g. a page-table entry,
  for `P`) reaches `cpuD` through that exact same slow-settling mux tree,
  just starting from an internal register instead. Surfaced when the
  default-memory-map change above pushed a `PageTable` register-readback
  path (`regs_N[7] -> cpuD[7]`, also 6 logic levels) to -0.928ns. Since
  `cpuD`'s only driver is that same mux (confirmed from the RTL), a second
  `set_multicycle_path` scoped `-from [get_registers *] -to cpuD[*]`
  covers every such path precisely, without over-relaxing anything that
  doesn't actually reach `cpuD`.

This Quartus run does *not* validate the actual 80-120ns access-window
budget against the external CPU/SRAM/Flash timing -- that's what
SimMemory's AC-timing enforcement is for; ordinary per-clock-edge SDC
constraints can't express a multi-tick external protocol window the way
simulation can.

`W65C02GlueTop` now implements the page-table MMU, the I/O holes (including
the Flash bank-override register -- see [Flash management](#flash-management-ecs)
below), a power-on reset counter for `CPU_RESB`, and the stretched-`PHI2`
generator described above.

## Testing

```
sbt hdl/test
```

runs the SpinalSim (Verilator-backed) test suite:

- `PageTableSpec` -- reset defaults, register read/write, window 0 hardwiring.
- `Phi2GenSpec` -- LOW/HIGH tick counts for both the fast and stretched paths,
  and that `isFlash` is latched at the LOW->HIGH transition rather than
  sampled continuously.
- `W65C02GlueTopSpec` -- bus-level integration: SRAM/Flash chip-select decode
  (including that window 15 defaults to Flash bank 0 while every other
  window, e.g. 8, defaults to SRAM), a page-register write actually
  re-mapping a window, PHI2 stretching end-to-end, and the `$00F0` Flash
  bank-override register -- disabled by default, substitutes the bank only
  for window 1 when it's Flash-selected, and never for any other window
  (Flash-selected or not) or SRAM.
- `W65C02RunCodeSpec` -- actually runs 6502 code against the DUT. `Cpu6502`
  (`hdl/src/test/scala/glue/sim/`) is a small, deliberately partial bus-cycle
  model of the CPU (a plain Scala class, not synthesizable) driven one PHI2
  cycle at a time by `SimSystem`, which also plays the part of SRAM/Flash
  (`SimMemory`: two 512K byte arrays, addressed the same
  `(page << 12) | (cpuA & 0xFFF)` way the real chips are). The opcode table is
  a `Map[Int, () => Unit]` built from a handful of addressing-mode helpers
  (zero-page/absolute/indexed/indirect-indexed/immediate/implied/branch/stack)
  -- growing the ISA later is additive (new helper if the addressing mode is
  new, new map entry for the opcode), not a rewrite. Current test
  hand-assembles a program that stores through window 1 while it's SRAM bank
  1, rewrites window 1's page register to bank 25, and confirms the very next
  accesses land in bank 25 instead -- i.e. a live remap actually redirects the
  bus, not just the register readback.
- `Cpu6502Spec` -- direct unit tests for `Cpu6502` itself, against a trivial
  flat 64K memory array rather than the full DUT/Verilator -- fast, and
  exercises `JSR`/`RTS`/stack round-trips, `ADC`/`SBC` carry/overflow,
  indexed/indirect addressing (including that page-crossing costs the real
  extra cycle -- and only when it actually crosses, for reads; writes always
  pay it), and confirms the exact cycle counts, not just final register
  values (e.g. asserting a page-crossing load *hasn't* completed yet after
  only the non-crossing cycle count).
- `W65C02Cc65Spec` -- the same bank-switch exercise, but built through the
  real cc65 toolchain (`firmware/w65c02/`, see below) instead of hand-encoded
  opcode bytes, proving the linker config/`crt0.s`/`cl65` invocation actually
  produce something `Cpu6502` can run -- including reading the linked
  `RESET` vector out of the binary rather than assuming an entry address.
  Building this program (through `cl65 -t none`, not a stock cc65 target) is
  what surfaced the need for zero-page addressing and `TXS` in `Cpu6502` in
  the first place: ca65 silently prefers zero-page over absolute whenever an
  operand fits in a byte, and `crt0.s` needs `TXS` to set up the stack pointer.
- `W65C02UartSpec` -- register-level and serial-waveform-level checks for the
  real UART: status defaults, a written byte decoded correctly off `txd` at
  115200 8N1, and a bit-banged `rxd` frame showing up correctly at `$00EE`
  with `$00EF`'s RX-ready bit set then cleared on read. See [UART](#uart)
  above for the two real bugs this test suite caught.
- `W65C02MonitorSpec` -- builds `firmware/w65c02/monitor.s` (see
  [Monitor](#monitor-v1) below) and drives a full scripted UART session
  against it: boot banner, a `D`/`M` deposit/examine round-trip, a `P n vv`
  bank redirect (verified by planting a sentinel byte at the new bank and
  reading it back through the remapped window, not by peeking the page
  register directly), and a `G` call that returns via the RAM trampoline.
  Uses the same `UartBridge` bit-banging `W65C02UartPtyDemo` uses for a real
  PTY, just wired to in-JVM `PipedInputStream`/`PipedOutputStream` pairs
  instead, so the whole session is a normal automated test.
- `SimMemorySpec` -- direct, fast unit tests for `SimMemory`'s Flash
  JEDEC command-sequence state machine (see
  [Flash management](#flash-management-ecs) below), calling `read`/`write`
  directly with synthetic `nowNs` values rather than driving the DUT: the
  real unlock+erase sequence clears exactly the target 4K page to `$FF` and
  leaves an adjacent page untouched, an out-of-order byte aborts with no
  effect, plain (non-command) Flash writes stay a no-op, and reads show the
  busy pattern until `nowNs` clears the real ~25ms default -- fast regardless
  of that realistic constant, since no PHI2 cycle is ever actually driven.
- `W65C02FlashCommandsSpec` -- builds `monitor.s` and scripts a UART session
  covering `E`/`C`/`S` (see [Flash management](#flash-management-ecs) below)
  against a real DUT, with a short, explicitly test-only `pageEraseNs`
  override (`SimMemorySpec` already covers the state machine and the real
  default's timing arithmetic directly and fast, so this test is about the
  real bus/firmware mechanics instead). Verifies an erased page reads back
  `$FF`, a Flash-to-SRAM copy lands the right bytes (checked via `mem.sram`
  directly), and a shadowed window both preserves its original content and
  becomes genuinely writable afterward.
- `BootstrapTopSpec` -- exercises `BootstrapTop` (see [Bootstrap](#bootstrap-flash-provisioning)
  below), the only DUT-level test with no `Cpu6502` at all, since `BootstrapTop`
  itself is the bus master: the test bench watches `page`/`cpuA`/`cpuD`/
  `flashCeN`/`weN`/`oeN` and responds the way SRAM/Flash actually would,
  the same role `SimSystem` plays for CPU-driven cycles with the master/slave
  roles reversed. Uses a small synthetic ROM (a deliberately varied test
  pattern, not real 6502 code) and short `pageEraseNs`/`byteProgramNs`
  overrides for speed, and confirms the target page ends up byte-for-byte
  matching `[pattern, then $FF padding]`, an adjacent page is untouched, and
  `done` (not `error`) is asserted. Two real bugs surfaced writing this test,
  both worth knowing if it's touched again: the test's cycle-boundary
  detector first tried inferring "a new bus cycle started" from
  `flashCeN`/`page`/`cpuA` changing, which breaks for back-to-back writes
  within one JEDEC sequence that legitimately repeat the same `(page, addr)`
  or hold `flashCeN` low across several command bytes -- fixed by watching
  `BootstrapTop`'s own internal `tickCounter === 0 && !flashCeN` (tagged
  `simPublic` as `cycleStart`, peeked directly rather than wired out as a
  real port -- the same idea as `W65C02GlueTop.ioHoleDrivesCpuD`). Second,
  capturing a write's data by reading it back through the shared `cpuD` net
  (the same tri-state-workaround pattern `W65C02GlueTestHarness` uses)
  silently returned stale data, because deasserting the test bench's own
  drive-enable signal doesn't force an immediate combinational re-settle of
  that net in this cosim -- fixed by peeking `BootstrapTop`'s internal
  `dataOut` signal directly instead, sidestepping the tri-state net
  entirely.

`SimMemory` enforces real AC timing rather than just modeling function: `read`/
`write` take the real elapsed simulated time (ns) the chip was actually
selected for (measured in `SimSystem` from the DUT's own generated `PHI2`,
not clk50 tick counts) and assert it met the real datasheet access time for
whichever chip was selected (SRAM 10ns, Flash 70ns) -- this is what actually
validates `Phi2Gen`'s tick budget against the real chips, rather than just
the decode logic. It caught a real bug while being added: `W65C02GlueTop`
was still instantiating `Phi2Gen` with old placeholder values
(`lowTicks=2, highTicksSlow=8`) instead of the datasheet-derived ones set as
`Phi2Gen`'s defaults earlier -- the explicit arguments at the call site had
never been updated to match. Deliberately under-provisioning
`highTicksSlow` (6 -> 2, 120ns -> 40ns) confirmed the check fires: `Flash
(SST39VF040-70) access time violated: chip was only selected for 40.0ns,
needs >= 70.0ns`.

Bus contention is also checked, two ways:

- `SimMemory.resolveChip` asserts `SRAM_CE#`/`FLASH_CE#` are never both
  asserted at once -- two physically separate chips sharing one data bus, so
  a decode bug selecting both would have real hardware driving conflicting
  data onto `cpuD`. Verified by temporarily making the DUT ignore `isFlash`
  in `FLASH_CE#`'s equation: `bus contention: SRAM_CE# and FLASH_CE# are both
  asserted -- two chips would be driving the shared data bus at once`.
- `SimSystem.checkControlSignals` confirms the DUT's own intent to drive
  `cpuD` (`W65C02GlueTop.ioHoleDrivesCpuD`, tagged `simPublic` so the test
  bench can peek it directly -- not wired out as a real port) is true in
  exactly the one case it should be (an I/O-hole read) and never otherwise.
  This one took two attempts to get right, which is worth knowing about: the
  first attempt asserted that a value driven onto the bus during a write read
  back unchanged, reasoning that if the DUT also wrongly drove `cpuD` the
  readback would show a corrupted value. Deliberately making the DUT drive
  `cpuD` regardless of `cpuRwb` (dropping that condition from
  `ioHoleDrivesCpuD`) proved that assumption wrong: the test still passed.
  SpinalHDL's `Analog` simulation doesn't model genuine multi-driver
  electrical contention (no `x` resolution) -- it silently resolves
  conflicting drivers, and in that scenario the resolution happened to favor
  whichever side the test bench itself was driving, so the corrupted value
  never appeared even though the DUT was genuinely misbehaving. Peeking the
  DUT's own drive-intent signal directly (rather than inferring it from bus
  values) doesn't have that blind spot, and the same deliberate-bug
  reintroduction now fails correctly: `DUT drive-intent for cpuD was true,
  expected false (true only for an I/O-hole read)`.

`Cpu6502` models real 6502 bus-cycle timing fully rather than approximating
it -- including the page-crossing penalty cycle for indexed/indirect
addressing (absolute,X/Y, `(zp),Y`) and for taken branches -- since this
project's whole point is testing the custom stretched-clock generator against
real timing, not just functional behavior. Remaining simplifications in
`Cpu6502`/`SimSystem`, to revisit as more of the ISA gets added: no
interrupts (`IRQ`/`NMI`/`BRK`/`RTI`), no decimal (BCD) mode for `ADC`/`SBC`,
indexed/indirect addressing only covers `LDA`/`STA` so far (zero-page,X,
absolute,X/Y, `(zp),Y` -- add more opcodes against the same addressing-mode
helpers as firmware needs them; `(zp,X)` indexed-indirect isn't implemented
at all yet), no real 65C02 reset sequence (the model's `pc` is just set
directly rather than fetched from `$FFFC/$FFFD` -- `W65C02Cc65Spec` reads
that vector out of the binary itself, but doesn't yet make the CPU model
fetch it the way real hardware would), and `cpuResB` isn't waited on (the
real POR counter is ~2^20 clk50 ticks, not worth paying in every test).

## Firmware (cc65)

`firmware/w65c02/` holds cc65 (`ca65`/`ld65`, via `cl65`) sources that run ON
the W65C02 -- not the FPGA, and not synthesized. `ca65` supports full W65C02
mode natively, matching the real chip.

- `w65c02.cfg` -- linker config for the FPGA's power-on-reset default memory
  map (see [Memory map](#memory-map)): every firmware program here targets
  the single Flash boot page (window 15, `$F000`-`$FFFF`) as long as nothing
  rewrites the page table -- true bank-switched (overlay) targets, and a
  real cl65/C runtime (constructors, BSS/DATA init), are later steps -- this
  is assembly-only for now. Zero page is deliberately restricted to
  `$0000`-`$00ED`: `$00EE`/`$00EF` (UART) and `$00F0`-`$00FF` (the Flash
  bank-override register plus page registers) are real hardware, not
  general-purpose zero page, so nothing should ever get linked on top of
  them. `RAM` starts at `$0200`, leaving `$0100`-`$01FF` as the 65C02's own
  hardware stack page. `ROM` is filled to a full 4K image (`$F000`-`$FFFF`,
  vectors included) so the linked binary can always be loaded verbatim into
  Flash bank 0, regardless of how little code it actually contains -- every
  program here (largest is the monitor, ~1.2KB) comfortably fits.
- `crt0.s` -- minimal startup (set the stack pointer, jump to `_start`); no
  interrupt handling yet, so NMI/IRQ/BRK all point at `RESET` rather than an
  undefined address.
- `examples/bankswitch.s` -- the program `W65C02Cc65Spec` builds and runs.
- `examples/echo.s` -- the UART echo loop `W65C02UartPtyDemo` builds and runs
  by default (see [UART](#uart)).
- `monitor.s` -- the monitor (see [Monitor](#monitor-v1) below). Lives at the
  top level rather than under `examples/` since it's the actual firmware, not
  a throwaway exercise program.

Build by hand with (from `firmware/w65c02/`):

```
cl65 -t none -C w65c02.cfg --cpu 65C02 -o out.bin crt0.s examples/bankswitch.s
```

Build intermediates (`*.o`/`*.bin`/`*.map`) are gitignored; `W65C02Cc65Spec`
builds fresh into a temp file on every run rather than committing a binary.

`W65C02GlueTop`'s `cpuD` is a real tri-state `Analog` pin (correct for
synthesis), which SpinalSim's poke/peek API can't drive directly -- reading a
sub-component's `Analog` port from a parent also hits a SpinalHDL Verilog
codegen bug (the read ends up referencing the child's internal port name,
which isn't in scope at the parent). `W65C02GlueTopSpec` works around both:
`W65C02GlueTestHarness` exposes plain ports for the bench and ties the real
`Analog` connection through its own local `Analog` net, and drives `clk50` by
hand (it's a plain named port, not SpinalSim's synthetic default clock, so
`dut.clockDomain.forkStimulus` silently drives the wrong thing here).

## Monitor (v1)

`firmware/w65c02/monitor.s` is a minimal WOZMON-style command interpreter
over the UART console -- boot to a banner, then repeatedly prompt `> ` and
accept:

| Command | Effect |
|---|---|
| `M aaaa` | examine 16 bytes starting at `aaaa` |
| `D aaaa bb [bb...]` | deposit one or more bytes starting at `aaaa` |
| `G aaaa` | call (`JSR`) `aaaa`; control returns here if/when it `RTS`s |
| `P` | list all 15 page-table entries (windows 1-15) |
| `P n` | show window `n`'s current page-table entry |
| `P n vv` | set window `n`'s page-table entry to `vv`, then show it |
| `E bb` | erase Flash bank `bb` (one 4K page) -- see [Flash management](#flash-management-ecs) |
| `C ss dd` | copy Flash bank `ss`'s 4096 bytes into SRAM bank `dd` |
| `S n dd` | "shadow" window `n`: copy its current content into SRAM bank `dd`, then repoint window `n` at `{SRAM, dd}` |

All addresses/bytes are hex, no `$` prefix (WOZMON convention). The one
deliberate asymmetry: `P`'s window number and bank are printed in *decimal*
(e.g. `window 1 -> {SRAM, bank 25}`) even though the `vv` argument that
produced that bank is typed in hex (`P 1 19` -- `$19` = 25) -- a bank/window
count reads more naturally as a plain number than a hex index.

No program loader in v1 (deferred to later) -- `G` is the only way to run
something, and it has to already be resident (deposited with `D`, or already
sitting in Flash/SRAM).

**Indirect JSR via a RAM trampoline**: the 6502 has no `JSR (indirect)`
instruction (and `Cpu6502` doesn't implement `JMP (indirect)` either), so `G`
can't jump to a runtime address directly. Instead it patches the two operand
bytes of a tiny `JSR`/`RTS` pair sitting in RAM (`trampoline`, in the `BSS`
segment -- has to be RAM since ROM/Flash can't be self-modified) and calls
*that*. This is a standard, legitimate 6502 idiom for indirect calls (real
monitors have done this since the Apple 1/KIM-1 days), not a hack specific to
this board.

**Zero-page usage** (within `w65c02.cfg`'s `$0000`-`$00ED` general-purpose
range): `STR_PTR` (2 bytes, argument to `print_string`), `ARG_ADDR` (2 bytes,
the parsed address argument -- also the base for `(ARG_ADDR),Y`
dereferencing in `M`/`D`), and eight one-byte scratch cells for
parsing/decimal-printing. The command-line buffer itself (`LINE_BUF`, 40
bytes) lives in ordinary RAM (`BSS`), not zero page.

Building the monitor is what drove most of `Cpu6502`'s ISA growth this round
-- see the `Cpu6502`/`Cpu6502Spec` bullets in [Testing](#testing). What it
actually exercises: real `JSR`/`RTS`/stack (subroutines -- `PHA`/`PLA` too,
saving `A` around `print_hex_byte`'s nibble split), `BCC`/`BCS` (hex-digit
validation), `ADC`/`SBC` (hex-digit and decimal-digit arithmetic), `ASL A`/
`ORA` (nibble packing), `INC` (digit counters), and indexed/indirect
addressing (`(ARG_ADDR),Y` for examine/deposit at a runtime address,
`zp,X`/`abs,X`/`abs,Y` for buffer indexing). A few other additions from the
same round -- `BPL`/`BMI`/`BVC`/`BVS`, `TAX`/`TAY`/`TXA`/`TYA`, `DEC`, `EOR`
-- were natural companions to add alongside those (same addressing-mode
helpers, cheap once the infrastructure existed) but aren't exercised by
`monitor.s` itself yet.

Verified two ways: `W65C02MonitorSpec` (see [Testing](#testing)) scripts a
full automated command sequence, and `W65C02UartPtyDemo` -- now parameterized
to take a firmware source path as `args(0)` (default `examples/echo.s`)
rather than being echo-only -- runs it live against a real terminal:

```
sbt "hdl/Test/runMain glue.boards.W65C02UartPtyDemo monitor.s"
```

then connect as described in [UART](#uart). Manually driven through the full
command set (`D`/`M` round-trip, `P` both bare-list and `n vv` set, `G`
via the trampoline, and `E`/`C`/`S` -- see
[Flash management](#flash-management-ecs) below) over a real PTY as part of
verifying this.

## Flash management (E/C/S)

Real Flash (SST39VF040) isn't simply memory-mapped-writable: erasing needs
the chip's actual JEDEC unlock command sequence, six writes to its own
*physical* addresses `$5555`/`$2AAA` (bank 5 offset `$555`, bank 2 offset
`$AAA` -- `page = addr >> 12`, `offset = addr & 0xFFF`):

```
1. $AA -> $5555   2. $55 -> $2AAA   3. $80 -> $5555
4. $AA -> $5555   5. $55 -> $2AAA   6. $30 -> <any address in the target page>
```

This project calls the erasable 4KB unit a **page** throughout (matching the
existing page-table/bank/window vocabulary), even though the datasheet calls
it a "sector" -- terminology only, same unit. Modeled fully in `SimMemory`
(unlock-sequence state machine, real ~25ms erase time via `DQ7`-style busy
polling) rather than approximated away -- see the `SimMemorySpec`/
`W65C02FlashCommandsSpec` bullets in [Testing](#testing) -- consistent with
this project's stance elsewhere (AC-timing enforcement, `Cpu6502`'s
cycle-accurate ISA) of not approximating real hardware behavior.

Two real, non-obvious problems came up building this, both worth knowing if
this ever needs touching again:

- **Neither unlock address is reachable through any window by default**
  (only window 15 is Flash by default at all, and it's bank 0, not bank 2
  or 5), and no *fixed* window convention would reach them robustly either,
  since any window can get remapped away later by other firmware. Solved
  with hardware: the Flash bank-override register at `$00F0` (see
  [Memory map](#memory-map)) lets `E` reach both fixed banks -- and the
  actual erase target -- through window 1 alone, without ever rewriting
  window 1's *real* page-table entry more than once each way (saved at the
  start, restored at the end).
- **The override is deliberately scoped to window 1 only, not any
  Flash-selected window.** The first working version applied it to whichever
  window was currently addressed; the instant `E` enabled it, the CPU's own
  next instruction fetch -- also Flash-selected, via window 15 where
  `monitor.s` itself lives -- got silently redirected into the override's
  bank too, corrupting execution. Confirmed by `W65C02FlashCommandsSpec`
  crashing into an unimplemented opcode the moment an erase actually
  started.
- **A second, easy-to-miss consequence of there being one physical Flash
  chip: it goes busy *chip-wide* while erasing, not just in the page being
  erased** -- so once triggered, `monitor.s`'s own Flash-resident code can't
  be fetched from again until it's done, even for banks that aren't the
  erase target. `E`'s trigger write and poll loop therefore can't run from
  the monitor's normal code at all; they run from `erase_stub`, a small
  fixed routine built once in RAM at boot (the same idea as `trampoline` for
  `G`, but needing no per-call patching, since it always targets window 1's
  fixed base address). Found this the same way as the first bug: the
  erase-triggering write worked, but the very next instruction fetch (the
  poll loop's own code) came back as Flash's busy status instead of a real
  opcode.

`C`/`S` don't need any of this -- Flash reads never require a command
sequence, only writes that change its content do -- so they just use
ordinary page-table writes through scratch windows 1/2 (`C`) or window 2
alongside whichever window is being shadowed (`S`).

## Bootstrap (Flash provisioning)

Everything above assumes the boot page (Flash bank 0, window 15's default --
see [Memory map](#memory-map)) already holds a boot program. Getting the
first image onto a real, blank Flash chip needs something else: there's no
CPU running yet to execute `E`/`C`/`S`, and nothing to load a program into
RAM from in the first place.

`BootstrapTop` (`hdl/src/main/scala/glue/boards/BootstrapTop.scala`) is a
**second, separate top-level FPGA image** -- its own `.sof`
(`boards/10m02sce144-bootstrap/`), not a mode of the normal `W65C02GlueTop`
-- whose only job is to provision that boot page. The boot image (currently
`monitor.s`) is baked directly into this bitstream's own on-chip ROM at
*build time*: no runtime JTAG data-transfer protocol is needed at all, just
the ordinary "load a `.sof`" every JTAG tool already does.

Intended real-hardware flow (see [Open items](#open-items) -- unverified,
no board exists yet):

1. JTAG-load `BootstrapTop`'s `.sof` as **volatile SRAM configuration**
   (not persistent programming).
2. It erases Flash bank 0 and programs it with the baked-in image, then
   asserts `done` (or `error` if a byte fails its read-back verify).
3. Reconfigure the FPGA back to the normal, already-persistently-programmed
   `W65C02GlueTop` image and reset. The W65C02 then boots normally via
   `$FFFC/$FFFD`, exactly as designed in [Memory map](#memory-map) -- no
   different from any other power-on.

### Why a separate image, and the `CPU_BE` wrinkle

While `BootstrapTop`'s FSM drives the shared bus, the real W65C02 must not
also be driving it. `CPU_BE` (bus enable) is exactly what real 6502-family
parts provide for this: driving it low tri-states the CPU's own
address/data/`RWB` outputs. So `BootstrapTop`'s `io` is genuinely different
from `W65C02GlueTop`'s, not a mode switch on the same one -- `cpuA` is an
FPGA-driven **output** here (`W65C02GlueTop` only ever reads it), and
`cpuBe`/`cpuResB` are held low for the component's entire lifetime (holding
the real CPU tri-stated and in reset throughout). Everything the bootstrap
doesn't need (`cpuRwb`, `cpuSync`, the UART pins, etc.) is simply omitted
from its `io` bundle -- `RESERVE_ALL_UNUSED_PINS_WEAK_PULLUP` (see
`bootstrap.qsf`) handles those safely.

### Sequencing

`BootstrapTop` drives the same JEDEC unlock+erase and unlock+program
sequences described in [Flash management](#flash-management-ecs) above, just
FSM-driven instead of firmware-driven, and with no page-table/override-
register indirection needed at all (there's no CPU generating addresses to
decode -- the FSM drives `page` directly): erase bank 0, then for every ROM
byte that isn't already `$FF` (nothing to clear -- programming can only
clear bits), unlock+`$A0`+data, poll for completion (comparing DQ7 against
*that byte's own* bit 7, not just erase's "wait for 1" shortcut -- see
`SimMemory`'s header comment for why that doesn't generalize), then a full
byte read-back-and-compare as a cheap extra safety net, since there's no CPU
running yet to recover from a bad write. `done`/`error` are simple status
outputs; how they eventually wire to an LED or test point is a real-PCB
question for later (see `bootstrap.qsf`).

### Building and verifying

```
sbt "hdl/runMain glue.boards.BootstrapTopVerilog"
```

builds `firmware/w65c02/monitor.s` through `cl65` and generates
`boards/10m02sce144-bootstrap/generated/BootstrapTop.v` from the real
compiled 4096-byte image. `sbt hdl/test` (see
[Testing](#testing)'s `BootstrapTopSpec` bullet) verifies the erase+program
bus sequencing itself against `SimMemory`, the same way every other piece of
this project has been verified -- just with `BootstrapTop` as the bus master
instead of `Cpu6502`.

This has actually been run (Quartus Prime Lite 25.1,
`quartus_sh --flow compile bootstrap` from `boards/10m02sce144-bootstrap/`):
0 errors, fits at 1045/2304 LEs (45%), 33 registers, 40/101 pins, closes with
positive slack in every corner (worst setup +3.196ns slow-85C, worst hold
+0.153ns fast-0C). `bootstrap.sdc` is simpler than `w65c02_glue.sdc` -- no
multi-window decode chain, so no `cpuA`-input-driven multicycle exception is
needed -- but making the boot image an on-chip ROM surfaced its own,
analogous timing gap: `checkByte`'s decision depends on a 4096-entry
*asynchronous* ROM read (`romMem.readAsync(byteIndex)`, a genuinely deep
combinational mux), and `programData` drives that same read's result
straight through to `cpuD` during a write. Both failed real Quartus timing
analysis under the default single-clk50-period assumption (-0.811ns, then
-0.108ns after a first fix) before being resolved the same two ways the main
design's own gaps were: giving `checkByte` real settling time (waiting a
full `busCycleTicks`, mirroring how bus-cycle states already treat the
Flash chip itself) fixed the state-register path outright, and a
`set_multicycle_path` scoped to `byteIndex -> cpuD[*]` (6 setup / 5 hold)
covers the `programData` write path, since `dataOut` is genuinely held
stable for that whole 6-tick bus cycle, not one.

As with the main design, this Quartus run validates only the FPGA's own
internal timing -- the real ~70-120ns JEDEC bus-cycle hold times are
protocol-level and validated instead by `SimMemory`'s AC-timing enforcement
in `BootstrapTopSpec`.

## Open items

- **The bootstrap flow itself (see [Bootstrap](#bootstrap-flash-provisioning))
  is unverified beyond simulation and a Quartus fit/timing run** -- no board
  exists yet, so JTAG-loading `BootstrapTop`'s `.sof` as volatile SRAM
  configuration, letting it run against a real SST39VF040, and reconfiguring
  back to the normal image have never actually happened. Only the erase+
  program bus-sequencing logic itself has been verified, in simulation
  (`BootstrapTopSpec`), the same as everything else in this list.
- **Booting from an on-chip BRAM ROM instead was tried and ruled out** --
  it would have deleted `BootstrapTop` outright (the reset vector would come
  from the bitstream, so no Flash provisioning step would exist at all), made
  the board unbrickable, and stopped the monitor executing from Flash while
  programming Flash. It doesn't work on the parts this board uses: **MAX 10
  "Compact" (SC) devices have no support for on-chip memory initialization.**
  Quartus declines to infer the memory at all (*"RAM logic is uninferred
  because MIF is not supported for the selected family"*, Info 276013) and
  spends logic on it instead; forcing inference with
  `INTERNAL_FLASH_UPDATE_MODE "SINGLE IMAGE WITH ERAM"` just moves the failure
  to a hard Fitter error (12629 on the 10M02SCE144, 16021 on the 10M04SCE144).
  The non-Compact `10M04SAE144` in the same EQFP-144 package does support it
  (verified: 457 LEs, ROM in M9K), but SC parts are substantially cheaper.
  Left in logic the ROM costs ~971 LEs for the current 1,183-byte monitor --
  61% of the 10M02, 35% of the 10M04 -- and shrinking the *window* saves
  nothing, since Quartus already optimises the `$FF` fill away (2K and 4K
  measured byte-identical). Only shrinking real code helps: 512 bytes costs
  ~431 LEs, 256 bytes ~226. So a small serial loader in ROM remains viable
  even on SC parts if the Flash-boot path ever needs replacing; the full
  monitor does not. Reverted in `8deb5fe`, which has the full measurements.
- **Tick-count timing budget accounts for the CPU/SRAM/Flash datasheets and
  now has a real (if placeholder) number for FPGA-internal decode delay** --
  Quartus reports the worst combinational path (`cpuA` -> `PageTable` ->
  `cpuD`) at ~16.5ns worst-case slow-85C, comfortably inside a clk50 tick, but
  board trace delay is still an unmeasured placeholder (2ns max/0.5ns min in
  `w65c02_glue.sdc`) -- revisit once a real PCB layout exists.
- **`OE#`/`WE#` are gated by the whole HIGH phase**, not a sub-pulse within
  it -- fine given the margin at the current tick counts, but revisit for
  write pulse width / data hold once flash programming timing is worked out.
- **UART has no FIFO** (single-byte TX/RX holding registers) and no hardware
  flow control beyond `CTS#` reflecting RX-holding-register-empty -- see
  [UART](#uart). `RTS#`/`CTS#` direction is assumed from the CH340E datasheet
  (`RTS#` a CH340 output, `CTS#` a CH340 input) -- not yet confirmed against
  the schematic.
- **No external reset input** exists on the netlist yet; `CPU_RESB` comes only
  from the FPGA's internal power-on counter.
- **Device speed grade / temperature suffix** for the Quartus `DEVICE`
  assignment -- neither netlist gives a `C8G`/`I7G`/etc. suffix, just
  `10M02SCE144` / `10M04SCE144`, so both `.qsf`s use a `C8G` placeholder. The
  timing numbers quoted above are only as good as that guess, and the 10M04
  fit's +0.742ns setup margin has the least room to absorb being wrong.
