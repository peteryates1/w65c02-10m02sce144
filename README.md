# w65c02-10m02sce144

A **W65C02S6TQG-14** single-board computer glued together by a programmable
logic device, written in **SpinalHDL**. The device sits on the 65C02's bus and is
the only thing connected to memory: it decodes addresses, generates chip-selects
for a banked SRAM and Flash, generates the CPU clock and reset, and -- on the
primary board -- holds the boot ROM the CPU starts from.

The project began on a **MAX10 10M02SCE144** (hence the repo name) and is moving
to an **EPM570T100C5** MAX II CPLD, which is now the primary target -- see
[Boards](#boards) and [Boot](#boot) for why.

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
| X1/X2 | 50MHz on the MAX 10 boards; 60MHz (`CLK`) on the EPM570 board, 5032 4-pad, output enable tied to 3V3 -- the EPM570 netlist does not yet name a part for it |
| J1  | U-F-M5SS-W-5 | USB micro-B, into the CH340E |
| CN1 | JST SM05B-SRSS | JTAG header (GND + TCK/TDI/TDO/TMS, pulled up via R3-R6) |
| H1-H4 | 16-pin 2.54mm headers | Unused FPGA IO broken out for prototyping |
| H5-H6 | 17-pin 2.54mm headers | The shared memory bus broken out (`CPU_A/D`, `PAGE`, `WE#`/`OE#`/`SRAM_CE#`/`FLASH_CE#`) |

### Bus topology

- `CPU_A0-15`, `CPU_D0-7`, and every 65C02 control line (`RWB`, `SYNC`, `MLB`,
  `VPB`, `BE`, `PHI2`, `RESB`, `IRQB`, `NMIB`, `SOB`) land **only on the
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
  `$0F00`/`$0F01`, plus an activity LED (LED1) driven from the CH340 itself,
  not the FPGA.

## Memory map

CPU_A15-12 (the top address nibble) select one of 16 4K windows via a page
table (`PageTable.scala`). The space falls into three zones, and the difference
between them is what decides where anything may be *linked*:

| range | zone | backing |
|---|---|---|
| `$0000`-`$0FFF` | **window 0** | hardwired `{SRAM, bank 0}` -- guaranteed at link time |
| `$1000`-`$EFFF` | **windows 1-14**, application program space | page-table entries: SRAM banks 1-14 at power-on, any of them re-pointable at Flash while running |
| `$F000`-`$FFFF` | **window 15**, the boot page | `{Flash, bank 0}` at power-on -- where the reset vector resolves |

The middle zone is the one worth being careful about: `$1000` is window 1's base,
so what backs it is a **runtime** property, not a link-time one. The linker
config calls it `APP` rather than "RAM2" for that reason -- it is where a program
larger than the 4K boot page lives (by mapping the windows it needs), not simply
more RAM. Only window 0 can be relied on to be RAM without consulting the page
table.

- **Window 0** (`$0000-$0FFF`) is hardwired to `{SRAM, bank 0}` -- not a
  register, so it can never be banked away. This protects the zero page, the
  stack, and the whole I/O block (all of which live in this window).
- **The I/O block is `$0F00`-`$0FFF`**, at the top of window 0. I/O is never
  paged: the hardware decodes the entire page as a hole -- chip selects off,
  writes to unimplemented addresses dropped, reads returning the hole default
  -- rather than only the addresses that decode to a register, so SRAM can't
  poke through the gaps and adding a register later can't silently take RAM
  away. Putting it in the one window that is never remapped means no other
  window has to account for it. Registers currently occupy `$0F00`-`$0F1F`;
  the block can extend backwards into `$0E00` if it ever needs to.
- **Windows 1-15** are real 8-bit registers at `$0F11`-`$0F1F` (window *N* ->
  `$0F10+N`), format `{memSel:1, bank:7}` (`memSel` 0 = SRAM / 1 = Flash,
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
- **`$0F10`** is window 0's slot and is reserved: window 0 is hardwired, so
  writes there are dropped and reads return 0. Excluding it from the decode
  also lets Quartus optimise away the 8 flip-flops of the page table's unused
  `regs(0)` padding -- measured, 528 LEs with it against 522 without.
- **`$0F02`** is the Flash bank-override register: `{enable:1, bank:7}`, same
  bit shape as a normal page-table entry. Whenever enabled *and* window 1
  specifically is both the one being addressed and already Flash-selected,
  its stored bank is substituted with this register's bank on the shared
  `PAGE` bus. Scoped to window 1 only -- not any Flash-selected window --
  because firmware itself executes from Flash too (window 15, its boot
  page); a broader override would redirect the CPU's own instruction
  fetches the instant it's enabled (see [Flash management](#flash-management-ecs)
  below for why this exists and how it's used).
- **`$0F00`/`$0F01`** are UART data/status -- see [UART](#uart) below.
- **`$0F03`** is the boot-overlay control register -- see [Boot](#boot) below.

The block lived in zero page (`$00ED`-`$00FF`) until it was moved out, and the
reason is worth recording: the 6502 issues spurious reads the program never
asked for, and two of them land in zero page -- `zp,X` re-reads its un-indexed
base, and `(zp),Y` re-reads its pointer's high byte. With a
read-with-side-effect register like UART data down there, whether a spurious
read was harmless depended on which register happened to sit next to a pointer
or an index base: `monitor.s`'s `LDA $F0,X` page-register indexing already spent
a spurious read on `$00F0` every time, harmless *only* because that register's
read had no side effect. At `$0F00` the whole class is structurally impossible,
since no spurious read can leave zero page except into the instruction stream.
It also hands back all 19 bytes of the scarcest space on the part, which cc65's
C runtime will want. The cost is one byte and one cycle per access, which only
shows up in the UFM-resident boot loop (~48us against an 87us budget, ~1.8x
margin), and **+2 LEs** net.

All of the above are "holes": decoded independently of the page table and
never passed through to SRAM (`SRAM_CE#` stays inactive for them, and the
FPGA drives `cpuD` itself on reads), so there's no bus contention between
SRAM's own output and the FPGA's registers.

### UART

A real UART (`spinal.lib.com.uart.UartCtrl`, 115200 8N1) is mapped at
`$0F00`/`$0F01`, no FIFO -- a single-byte TX/RX holding register each, so
firmware must poll status before every access, like a classic 6551/16450
rather than a buffered UART:

- **`$0F00`** (data) -- write to transmit; read to receive (clears RX-ready).
- **`$0F01`** (status, read-only) -- bit0 = RX ready, bit1 = TX ready.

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
(200ns, 5MHz) Flash cycle at 50MHz, both comfortably inside the CPU's
125ns/8MHz minimum. At the EPM570 board's 60MHz the same `(4, 4, 6)` tick
counts give a 133.3ns (**7.5MHz**) SRAM/IO cycle and a 166.7ns (6.0MHz) Flash
cycle. FPGA-internal decode delay is now characterized on the real device --
`cpuA` -> `page` 21ns, phi2 register -> `OE#` 8ns, worst-case slow-85C on the
C5 -- so the Flash window's budget (100ns against 8 + 70 + 15 = 93ns needed)
has ~7ns of real margin; board trace delay is still a placeholder.

## Project layout

```
build.sbt                      sbt root (mirrors the atari800-spinalhdl layout)
hdl/src/main/scala/glue/boards/ SpinalHDL board tops
hdl/src/test/scala/glue/sim/    the sim-only 6502 CPU model + memory model (see Testing)
boards/epm570t100c5/            Quartus project for the primary board (EPM570T100C5),
                                plus its generated/ Verilog, .sdc and bootloader.mif
boards/10m02sce144/             Quartus project (device: MAX10 10M02SCE144)
boards/10m04sce144/             Quartus project for the 10M04SCE144 board (see Boards below)
boards/epm1270t144c5/           Quartus project for the EPM1270T144C5N board
boards/coreep4ce6/              Quartus project for the CoreEP4CE6 bring-up test bed
boards/10m02sce144-bootstrap/   Quartus project for BootstrapTop (see Bootstrap below)
firmware/w65c02/                cc65 (ca65/ld65) sources that run ON the W65C02, not the FPGA
tools/                          host-side scripts that talk to a running board
```

## Boards

The RTL is device-independent -- what differs between boards is the `.qsf`'s
`DEVICE` line and its pin assignments, both of which come straight from that
board's netlist.

| Project | Device | Package | Netlist |
|---------|--------|---------|---------|
| `boards/epm570t100c5/` **(primary)** | EPM570T100C5 | TQFP-100 | `Netlist_PCB1_2026-11-18.enet` |
| `boards/10m02sce144/` | 10M02SCE144C8G | TQFP-144 | `Netlist_w65c02-10m02sce144.enet` |
| `boards/10m04sce144/` | 10M04SCE144C8G | EQFP-144 | `Netlist_w65c02-10m04sce144.enet` |
| `boards/epm1270t144c5/` | EPM1270T144C5N | TQFP-144 | `Netlist_65c02-epm1270.enet` |
| `boards/coreep4ce6/` *(test bed)* | EP4CE6E22C8 | EQFP-144 | `Netlist_CoreEP4CE6_Test.enet` |

The **EPM570T100C5** (a MAX II CPLD) is now the primary target and the two MAX 10
boards are on their way out. Two things drove the move: only the C5 speed grade
is obtainable, and -- unlike the MAX 10 "Compact" parts, which cannot
pre-initialize on-chip memory at all -- the EPM570's 1KB UFM *is* programmed as
part of the POF, which is what makes a self-sufficient boot ROM possible (see
[Boot](#boot) below). It runs a **60MHz** reference rather than 50MHz, which is
worth being precise about: each PHI2 phase is a whole number of reference ticks,
so four ticks have to cover the W65C02S's 63ns tPWL minimum at 3.3V, capping the
reference at **63.49MHz**. Above that a fifth tick appears and PHI2 gets
*slower* -- 64MHz yields 7.11MHz and 66.666MHz yields 6.67MHz, against 7.5MHz at
60MHz (and 6.25MHz at 50MHz). `BoardConfig` in `W65C02GlueTop.scala` carries the
per-board frequency and tick counts; `W65C02GlueTopVerilog` generates every
target so they cannot drift apart.

Measured on the real device (Quartus 18.1, EPM570T100C5, slow 85C): **522/570
LEs (92%)**, UFM 1/1, 51/76 pins, worst setup **+2.584ns** and worst hold
**+1.403ns** against the 16.667ns clock, fully constrained for both. Closing
60MHz on the C5 *requires* the `pageTable`/`overlayOn` multicycle in that board's
`.sdc` -- held to a single period those paths miss by -2.447ns.

`boards/epm1270t144c5/` is the same architecture on a bigger MAX II: 1270 LEs
against the EPM570's 570, in a 144-pin package. The design fits unchanged --
**522/1270 LEs (41%)**, UFM 1/1, 48/116 pins, worst setup +2.166ns and worst hold
+1.415ns against the 20ns clock, fully constrained for both -- and the extra
logic is the point. The things that were mutually exclusive on the EPM570 (a UART
FIFO, `UfmBootRom`'s word cache, header I/O decode) all fit here at once, with
roughly 750 LEs still spare. The board itself also carries far more: 58 spare I/O
on headers J1-J3, four user LEDs on pins 67-70, and an SD socket on J5.

Differences from the EPM570, all carried by `BoardConfig.epm1270`:

- **50MHz** (X1, pin 18) rather than 60MHz, which costs CPU speed: a 160ns
  (6.25MHz) SRAM cycle where the EPM570 manages 133ns (7.5MHz). The config
  matches the oscillator actually fitted, but **60MHz closes on this device**
  and has been measured doing so: worst setup +1.139ns, worst hold +1.272ns,
  fully constrained, 523 LEs, with `lowTicks` 4 still clearing tPWL (66.7ns
  against 63ns) and `highTicksSlow` 5 still covering the 55ns Flash (83.3ns
  against 78ns). X1 is a 4-pin can, so that is an oscillator swap away and
  worth 7.5MHz instead of 6.25MHz.

  Do not try to infer this from the slack figures: at 50MHz the worst setup
  slack comes from a path governed by `set_max_delay 35.0` or by a 4-period
  multicycle, neither of which scales with the clock, so subtracting it from
  the period does not give a critical-path delay. An earlier revision of this
  section did exactly that and concluded 60MHz would not close. It does.
- `highTicksSlow` **5, not 6**: the Flash is an SST39LF040-**55**, where every
  other board here has a 70ns part. 55ns + 15ns tDSR + ~8ns strobe delay = 78ns,
  so five 20ns ticks (100ns) is honest where four (80ns) would leave 2ns.
- **No flow control**: the MCP2221A brings out only URX, UTX and RST#.
- **`drivesSob = false`**: U1.36 (SOB) is tied to 0V on the PCB rather than
  routed to the CPLD, so the port is elided instead of driving nothing. Harmless
  -- a *negative transition* sets V, and the datasheet (3.12) calls SOB "not
  recommended in new system design".
- **`CPU_RDY` has no pull-up resistor at all**, unlike the EPM570's R11. Rather
  than driving it push-pull as the CoreEP4CE6 does -- which fights the CPU the
  moment firmware executes `WAI`, since RDY is bidirectional -- pin 139 is
  reserved as a tri-stated input with the CPLD's own programmable weak pull-up
  enabled. Verified honoured in the fitter's pin report (`Weak Pull Up: On`,
  user-assigned), so **`WAI` keeps working on this board**, which it cannot on
  the test bed.

### Both UART signals run out of spec -- and work anyway

**U5 (MCP2221A) pin 1 `VDD` is wired to VBus**, so the bridge runs at 5V: the
datasheet's 5V configuration, with the internal regulator's output decoupled on
`VUSB` (U5.11 + C19). Each signal to the CPLD carries only the bridge pin, the
CPLD pin and a J3 header pin -- `uTx` = {U5.6, U2.12, J3.19}, `uRx` = {U5.5,
U2.13, J3.21}, `uRst` = {U5.4, U2.14, J3.22} -- with no series resistors and no
level shifter. **The CoreEP4CE6 carrier is wired identically** (its `VDD` net
includes `USB1.1 VBUS`, and `TxD`/`RxD` run bare between U5 and the FPGA), and
its UART works: `K`, then a 4096-byte image at full line rate with nothing
retried, then an interactive monitor session. So this is a margin question, not
a functional one.

| | | |
|---|---|---|
| board -> host | CPLD drives `uRx` at 3.3V; `URx` is a Schmitt-trigger input spec'd `VIH` >= 0.8x`VDD` (DS20005565E, D041) = **4.0V** at `VDD`=5V | below the guaranteed high, but works -- see below |
| host -> board | bridge drives `uTx` at `VDD`-0.7 minimum into a 3.3-V LVTTL input whose absolute maximum is **4.6V** | input clamp to VCCIO conducts while the line idles high, current limited only by the MCP's driver and landing in the 3V3 rail |

The first row is the one to read carefully, because it is easy to over-read. A
guaranteed-`VIH` spec says where a high **must** be recognised, not where it must
fail; below it the behaviour is simply unspecified, and the part is free to work.
The datasheet publishes no typical for that Schmitt threshold, so it gives no way
to bound the actual margin at 3.3V in either direction -- which is exactly why
the CoreEP4CE6's measured result is the authority here and the spec number is
not.

Running U5 at 3.3V instead -- pin 1 onto 3V3, pin 11 (`VUSB`) tied to pin 1, per
the datasheet's 3.3V configuration -- puts both directions in spec and moves no
other net, since U6 (AMS1117-3.3) already regulates 3V3 from VBus. It is worth
doing, and free before U5 is fitted, but it is an **improvement rather than a
prerequisite**: what is unquantified on one part at room temperature is what
-40..+85C, VBus anywhere in its 4.75-5.25V range (pushing `VIH` to 4.2V) and
part-to-part spread eat into. The activity LEDs keep working either way, since
their anodes stay on VBus through R5/R6 and a 3.3V high still leaves a red LED
dark.

So **nothing here blocks this board's UART** once U5 is fitted and J6 plugged.
The reason the host sees nothing today is not yet established, and the
development VM cannot establish it: **USB reaches that VM only by per-device
passthrough**, so a device missing from its `lsusb` may simply be on a host port
that is not forwarded, or plugged into something other than that host. Absence
there is weak evidence about hardware; presence is reliable. Settle it on the
physical host instead -- `lsusb`, or `dmesg -w` while plugging the board in. What the EPM1270 has demonstrated is that it programs over
JTAG and reads back bit-identical to the POF, so the CPLD, its configuration
flash, the UFM boot ROM image and the JTAG path are good. Whether the
oscillator, the CPU and the SRAM are alive is still untested -- see the LEDs
below, which can answer it without the bridge.

`PIN_14` (`uRst`) is deliberately unassigned, and should stay that way: `RST` has
an **internal pull-up** (DS20005565E pin table), so a tri-stated CPLD pin lets
the bridge run. The CoreEP4CE6's R5 (10k to VBus) is the datasheet's recommended
1-10k external pull-up, which this board omits precisely because it routes the
pin to the CPLD instead. If the design ever wants to reset the bridge it should
drive `uRst` **low** and tri-state to release: driving low is unambiguously in
spec, where driving a 3.3V high into `RST`'s unpublished threshold is not.

### J6 has no CC pull-downs, so it needs an A-to-C cable

The USB-C receptacle gets `d+`/`d-` right -- A6/B6 and A7/B7 are both wired, so
the port is orientation-independent -- but **CC1 (A5) and CC2 (B5) are
unconnected**, and the board carries no 5.1k resistor anywhere (R1-R4 are the 1k
JTAG pull-ups, R5-R11 the 680R LED resistors). Without an Rd pull-down on each
CC pin the board is not a compliant Type-C sink: a Type-C source sees no
attachment and never turns VBUS on, so a **C-to-C cable delivers no power at
all**. A legacy A-to-C cable works, because a Type-A host's VBUS is live
unconditionally. The fix before population is two 5.1k resistors, CC1 and CC2
each to 0V.

This is also why the CoreEP4CE6 never hit it and is no guide here. **The EPM1270
is the only board in the tree with a Type-C connector**, so it is the only one
that ever needed CC pull-downs: the carrier's `USB-231-ARY` brings out
VBUS/D-/D+/GND with no CC pins in the footprint at all, and its VBUS is therefore
unconditional. The EPM570 and both MAX10 boards fit no USB connector and rely on
an external dongle. So a working CoreEP4CE6 says nothing about whether this
board's VBUS ever turns on.

This matters for diagnosis as much as for power, because it is one of several
ways to get a board that programs over JTAG but never enumerates. The others are
bad solder on the connector -- note that VBUS (A4/A9) and GND (A1/A12) are large
pads while `d+`/`d-` are not, so power arriving says nothing about the data pair
-- and an unpopulated or misplaced U5. Note that a **genuine** USB-Blaster is
not a candidate: its header pin 4 VCC(TRGT) supplies its own level shifters and
draws from the target rather than sourcing into it, so with no headers wired the
only possible supply is J6. LED7 lit therefore does prove VBUS is present.

What VBUS present does *not* prove is that U5 can enumerate, and the datasheet
names the part that is easy to leave off: **the VUSB pin requires an external
bypass capacitor of 0.22-0.47 uF**, and the USB transceiver draws its power from
VUSB through the internal LDO. C19 is 470n, at the top of that range -- so if C19
is absent the transceiver has no stable supply and the device stays silent with
VDD perfectly healthy. In dependency order, enumeration needs: U5 fitted and
oriented; U5.1 (VDD) and U5.14 (VSS) soldered; **C19 on U5.11**; and J6's A6/B6
(`d+`) and A7/B7 (`d-`) through to U5.13/U5.12. RST needs nothing, since the
internal pull-up releases it, and no crystal is required -- the MCP2221A runs
from an internal oscillator.

A failing enumeration attempt in the host's log (`device descriptor read/64,
error -71` and similar) means U5 is alive and points at C19 or the data pair.
Total silence means `d+`/`d-` never connect, or U5 is not there.

**LED7 separates these without instruments.** It sits on 3V3 through R11, so it
is lit whenever the rail is up. With the Blaster unplugged and only the USB-C
cable connected: LED7 lit means VBUS, U6 and the connector's power pads are all
good, so a failure to enumerate is in `d+`/`d-` or U5 itself; LED7 dark means no
VBUS, i.e. the cable type above, the connector's solder, or U6. If LED7 only
lights when the Blaster is attached, the Blaster is powering the board and USB-C
is delivering nothing.

### Observability without the UART: four LEDs on CPLD pins

This board can be made to talk without the bridge, a scope or a logic analyser,
which the EPM570 board cannot. Four LEDs hang directly off CPLD pins,
**active-high**, each through a 680R resistor to 0V -- so driving the pin high
lights it:

| CPLD pin | chain | also on |
|---|---|---|
| 67 | R7 -> LED3 -> 0V | J2.8 |
| 68 | R8 -> LED4 -> 0V | J2.7 |
| 69 | R10 -> LED6 -> 0V | J2.6 |
| 70 | R9 -> LED5 -> 0V | J2.5 |

(The resistor-to-LED pairing is scrambled in the netlist -- 69 goes through R10
to LED6, 70 through R9 to LED5 -- which matters only when probing a specific
part.) LED7 is not a user LED: it sits on 3V3 through R11, so it is a power
indicator, lit whenever the regulator is up. LED1/LED2 are the bridge's own
activity LEDs on U5's GP0/GP1, anodes on VBus, driven by the MCP2221A rather
than the CPLD.

A counter driving one of these is enough to prove the 50MHz oscillator, the
CPLD's VCCINT/VCCIO rails and the fabric all work, and the remaining three can
carry a status code -- PHI2 alive, reset released, SYNC seen, a write to SRAM
acknowledged. Pins 67-70 are also on J2, so the same signals are probeable at
the header. None of the four is assigned by `w65c02_glue.qsf`, so they are
currently tri-stated inputs and dark.

`boards/coreep4ce6/` is a **bring-up test bed**, not a product: a Waveshare
CoreEP4CE6 (EP4CE6E22C8, Cyclone IV E) on a carrier that reproduces the same
topology in through-hole parts -- a real WD65C02 in DIP-40, a 512Kx8 SRAM and a
512Kx8 Flash socket, an MCP2221A USB-UART -- so the design drops onto it
unchanged and can be run with a JTAG cable attached. Four things differ from the
primary board, all carried by `BoardConfig.coreEp4ce6`: 50MHz (the core board's
own oscillator, pin 23); `highTicksFast` 5 rather than 4, because its SRAM is a
55ns AS6C4008 where the primary board has a 10ns part; no flow control (the
carrier leaves the MCP2221A's RTS#/CTS# unwired); and it drives `CPU_RDY`,
because that net has no pull-up fitted -- which means **firmware there must never
execute `WAI`**. It boots from an on-chip **M9K** ROM rather than a UFM: Cyclone IV initialises
memory from the programming file, so the image is baked in at synthesis and
needs no provisioning step, independently of whatever is in the Flash socket. 421/6272 LEs (7%), 8192 memory bits, closing 50MHz in all
three timing corners.

Its MCP2221A is wired to VBUS, so it drives 5V into a 3.3V FPGA input, and the
FPGA drives 3.3V back into a `URx` pin whose guaranteed `VIH` is 4.0V at that
supply. Both are out of spec and both have worked at full line rate throughout
bring-up; moving its `VDD` to 3V3 (and tying VUSB to VDD, which is how the
datasheet specifies 3.3V operation) is the fix, and buys margin rather than
function. The EPM1270 section discusses this in full, since it applies there
identically. The Flash socket's SST39SF040 is a 5V part, which is
why the boot ROM is on-chip rather than in Flash -- but the socket is populated
and the chip works; see the Flash sections above.

That board has been brought up, and now **boots from Flash the way the EPM570
and EPM1270 are meant to**. Configured over USB-Blaster, the CPU fetches its
reset vector from the M9K boot ROM, which listens briefly for a host's `L`,
probes Flash bank 0 at `$1FFC`/`$1FFD`, finds `$F000` there and hands over --
with no host attached and nothing sent over serial:

```
> P F
window 15 -> {Flash, bank 0}
```

That is the whole proof: the code answering the prompt is in Flash, reached
through window 15, and the page table is still the untouched power-on default
(windows 1-14 on SRAM banks 1-14) -- which the serial-loader path would not have
left, since it repoints window 15 at SRAM bank 15.

The serial path still works and is still the recovery route: build with
`-DNOFLASH=1` (or just spam `L` during the listen window) and the loader
acknowledges with `K` as before.
Loading `monitor.s` over the UART then proves the MMU on real silicon:
`DE AD BE EF` deposited through window 1 at SRAM bank 1, `P 1 19` to bank 25
showing unrelated contents, `P 1 01` back again, and all **sixteen** bytes of the
original page returning identically -- uninitialised garbage included, so the
remap is non-destructive rather than merely preserving the bytes under test. `G`
then ran a deposited `RTS` out of banked SRAM and returned to the prompt. Quartus
18.1.1 on that host reproduces this workstation's fit exactly: the same 421 LEs,
8192 memory bits, +4.585ns worst setup and +0.187ns worst hold.

### Standalone boot: the EPCS16 configuration flash

Everything above configures the Cyclone IV over JTAG, which is SRAM
configuration -- it lasts until power-down. For the board to come up on its own
the bitstream has to go into the module's **EPCS serial configuration flash**,
which the FPGA reads in Active Serial mode at power-on. `sbt
configFlashCoreEp4ce6` does that. Combined with the monitor already living in
Flash bank 0, the result is a board that powers up into a running system with
nothing attached but power.

**The device is an EPCS16**, established by reading it rather than from a
datasheet -- Waveshare's pages refuse automated fetches. With the Serial Flash
Loader configured, the programmer reports `Device 1 silicon ID is 0x14`, which is
EPCS16; EPCS4 is `0x12`, and EPCS64 (`0x16`) is rejected outright with "Can't
recognize silicon ID". It is a setting (`-DepcsDevice=...`) rather than a
hardcode, but the default is the measured value. The blank-check also failed
before the first write, i.e. the device arrived with something already in it,
presumably a factory demo.

No RTL or pin change was needed: the Active Serial pins -- ASDO/DATA1 (6),
nCSO (8), DCLK (12), DATA0 (13) -- are all reserved and unused by this design,
as the fitter's pin report confirms, and MSEL[2:0] (94/96/97) are strapped on the
module.

**The two-step is the part worth recording.** Programming a `.jic` writes the
flash *through* the FPGA, which must first be configured with a Serial Flash
Loader. The Programmer GUI does that implicitly; the command line does not, so
`quartus_pgm -o "p;x.jic"` on its own fails with `Flash Loader IP not loaded on
device 1` -- which looks like a cable or device problem and is neither. Quartus
ships prebuilt SFL images keyed by JTAG IDCODE, so the task loads
`sfl_enhanced_01_020f10dd.sof` first (020F10DD being the EP4CE6's IDCODE, shared
with the Cyclone 10 LP 10CL006 -- which is why `jtagconfig` names both) and then
programs the `.jic`.

The task leaves the FPGA holding the SFL rather than this design, so a **power
cycle** is required to run what was just written. That is also what makes the
result unambiguous: a power cycle clears SRAM configuration, so anything running
afterwards came from the EPCS.

**Confirmed on hardware, 2026-12-07.** With the FPGA still holding the SFL, the
board was power-cycled with nothing attached but power, and the UART produced:

```
00 00 00 ... (90 bytes)
W65C02 MONITOR

>
```

The leading nulls are the power-up transient -- `txd` floats low before the
FPGA's I/O pull-ups come alive, which a UART reads as a run of null frames -- and
then the banner. Nothing but power was connected: the FPGA configured itself from
the EPCS16, its POR released the CPU, the boot ROM probed Flash bank 0, found
`$F000` at `$1FFC`/`$1FFD` and handed over. **That is the whole chain working
unattended**, and it is the point this board was built to reach.

So the board is now a self-contained computer: FPGA configuration in the EPCS16,
the monitor in Flash bank 0, and `W` to update that Flash from the monitor
itself. JTAG and the serial loader are development conveniences from here, not
requirements.

One thing that makes power-on safe here, worth knowing because it is not
obvious: during configuration the FPGA's user I/O are tri-stated with weak
pull-ups, so `cpuResB` and `cpuBe` float high -- the CPU is neither held in reset
nor tri-stated. It does not matter, because `cpuPhi2` is also an FPGA output and
therefore static during configuration. A 65C02 with no clock edges cannot
execute anything, so the bus stays quiet until the FPGA takes over and its POR
asserts reset properly.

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

## Prerequisites

Verified versions, which is what matters for reproducing the numbers quoted in
this README:

| tool | version here | how |
|---|---|---|
| JDK | Oracle 1.8.0_202 **or** OpenJDK 21.0.13 | both run the full suite green, so sbt and SpinalHDL are indifferent here |
| sbt | 1.9.9 | **pinned** by `project/build.properties`, so the launcher's own version doesn't matter -- it fetches this one |
| Verilator | 5.032 (Debian 5.032-1+b2) | `apt install verilator` -- needed by SpinalSim for every `hdl/test` |
| cc65 | `cl65` V2.18 (Debian 2.19-2) | `apt install cc65` -- needed by the specs that build real firmware, not just by hand |
| Quartus Prime Lite | 18.1.1 Build 646 | Intel/Altera download; supports MAX II, MAX 10 and Cyclone IV E, all three of which this repo targets |

The CoreEP4CE6 test bed's host is set up with exactly this list (OpenJDK 21,
Verilator 5.032 and cc65 2.19-2 from Debian 13, the sbt 1.9.9 launcher, Quartus
18.1.1 via a read-only share) and runs 55/55, so the whole loop -- generate,
simulate, fit, program, talk to the board -- happens on the machine the hardware
is attached to.

Notes worth knowing before a first build:

- **Verilator and cc65 are not optional.** `W65C02Cc65Spec`, `W65C02MonitorSpec`
  and `W65C02BootSpec` invoke `cl65` to assemble real firmware and run it, and
  every DUT-level spec needs Verilator. A checkout with neither will fail most
  of the suite rather than skipping it.
- **sbt is not in Debian's archive.** Either add scala-sbt's apt repository, or
  drop the 1.9.9 launcher tarball somewhere on `PATH` -- the pinned version in
  `project/build.properties` means both end up running the same sbt for this
  build.
- **Scala itself is not installed.** `build.sbt` declares
  `scalaVersion := "2.13.18"` and sbt resolves the compiler and standard library
  from Maven like any other dependency, along with the SpinalHDL jars. A distro
  `scala` package is unnecessary and risks putting a different version on `PATH`.
- The first `sbt` run downloads ~100MB of those jars, so it needs network access
  once.
- Quartus is only needed to fit/program a board; the RTL, the simulation and the
  firmware all build without it.

## Building

Everything -- firmware, Verilog, bitstream, and getting an image onto a running
board -- is driven from sbt. There is no makefile, deliberately: sbt is already a
hard dependency because it is what generates the Verilog, and the CoreEP4CE6's
boot ROM is a *generation-time* input, so "assemble the firmware, then generate"
is a real ordering constraint. Expressed as a task dependency the wrong order
becomes impossible rather than merely documented, which matters more here than
it sounds -- the two boot ROM variants differ only by `-DNOFLASH`, are both
exactly 1KB, and a stale one would sail straight through the generator's size
check.

| task | produces |
|---|---|
| `sbt bootRomFlash` | `firmware/w65c02/bootloader.bin`, the 1KB boot ROM that probes Flash |
| `sbt bootRomNoFlash` | `firmware/w65c02/bootloader-noflash.bin`, `-DNOFLASH=1`, for a board with an empty socket |
| `sbt ufmMif` | `boards/epm570t100c5/bootloader.mif`, through `bin2mif.py` |
| `sbt "appImage monitor.s"` | `firmware/w65c02/monitor.bin`, a 4096-byte application image |
| `sbt generateGlue` | Verilog for the EPM570, EPM1270 and 10M02SCE144, from one generator object |
| `sbt generateCoreEp4ce6` | `boards/coreep4ce6/generated/`, after assembling the boot ROM it embeds |
| `sbt fitEpm570`, `sbt fitEpm1270` | full Quartus compile; depend on `ufmMif`, because Quartus initialises the UFM from it |
| `sbt fitCoreEp4ce6` | ditto for the test bed -- 26s from clean, including firmware and generation |
| `sbt programCoreEp4ce6` | configures the FPGA over USB-Blaster |
| `sbt configFlashCoreEp4ce6` | writes the CoreEP4CE6's EPCS16 serial configuration flash, so the FPGA configures itself at power-on |
| `sbt programEpm570`, `sbt programEpm1270` | writes the CPLD's configuration flash and UFM -- **non-volatile**, so the board self-boots afterwards with no host attached |
| `sbt "bringUp monitor.s"` | assembles, configures, and loads over serial -- 7s to a live prompt |

Each `fit` prints the resource and timing summary that matters rather than
Quartus's several thousand lines of progress: the worst-case slacks per corner,
whether the design is fully constrained, and the fitter's LE/pin/memory counts.

`bringUp` forwards anything after the source name to `tools/w65c02load.py`,
quoted arguments included, so a scripted hardware check is one line:

```
sbt 'bringUp monitor.s -c "D 1000 5A" -c "M 1000"'
```

Tool locations are settings, not hardcoded paths, so a second Quartus install or
a different port needs no edit:

```
sbt -DquartusBin=/opt/altera/25.1/quartus/bin fitCoreEp4ce6
sbt -DserialPort=/dev/ttyUSB0 "bringUp monitor.s"
```

### The MAX 10 boards

These have no fit task of their own: they predate the current work, and the
EPM570 is the primary board now (see [Boards](#boards)). `generateGlue` already
emits their Verilog, because a single generator object covers every board whose
boot ROM is not a generation-time input:

```
sbt "hdl/runMain glue.boards.W65C02GlueTopVerilog"
```

generates `boards/epm570t100c5/generated/` *and*
`boards/10m02sce144/generated/W65C02GlueTop.v`, the latter referenced by
`boards/10m02sce144/w65c02_glue.qsf`. Open that `.qsf` in Quartus Prime Lite (or
run `quartus_sh --flow compile w65c02_glue` from `boards/10m02sce144/`) to fit
and generate a `.pof`/`.sof`.

This has actually been run (Quartus Prime Lite 25.1): 0 errors, fits at 444/
2304 LEs (19%), 236 registers, 51/101 pins (50%), all pin assignments legal
(these are the current, post-UART, post-Flash-management, post-default-map
numbers -- an earlier revision of this doc cited a stale 282 LEs/145
registers figure measured before the UART peripheral existed, and never
updated after).
`w65c02_glue.sdc` constrains the reference clock (`clkRef`) plus `set_input_delay`/`set_output_delay`
on every other port (board-trace-delay numbers are placeholders -- there's no
PCB layout yet to measure real trace lengths from), so the design is now
*fully* constrained and closes with positive slack in every corner (worst
setup +4.862ns slow-85C, worst hold +0.153ns fast-0C). Getting there
surfaced two real multicycle-path gaps, both the same underlying issue from
two different sources:

- Every FPGA output here is a purely combinational function of
  `cpuA`/`cpuRwb` (no registered I/O stage), so plain single-clkRef-period
  analysis was checking a 20ns budget against the `cpuA` -> `PageTable`
  register-array mux -> `cpuD` decode chain (6 logic levels, ~16.5ns
  worst-case) -- and failed at -0.532ns before a `set_multicycle_path`
  (4 setup / 3 hold) was added reflecting that this path actually has the
  entire LOW phase (>= 4 clkRef periods) to settle, not one.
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
  re-mapping a window, PHI2 stretching end-to-end, and the `$0F02` Flash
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
  `BRA`/`STZ`/`JMP (abs)` cycle counts (including that a page-crossing `BRA`
  costs a 4th cycle, measured against the PC *after* the operand fetch rather
  than the instruction's own page, and that the W65C02S's indexed page-crossing
  penalty cycle re-reads the last instruction byte),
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
  115200 8N1, and a bit-banged `rxd` frame showing up correctly at `$0F00`
  with `$0F01`'s RX-ready bit set then cleared on read. See [UART](#uart)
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
not clkRef tick counts) and assert it met the real datasheet access time for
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
real timing, not just functional behavior.

65C02-specific opcodes get added to the model when firmware wants them, rather
than firmware being written around their absence -- a missing opcode silently
constrains what the firmware is allowed to be, which is the wrong way round.
`BRA` and `STZ` (all four addressing modes) were added for exactly that reason:
`bootloader.s` had been contorted into `JMP`s where a branch reads better and
`LDA #$00`/`STA` where `STZ` would do. Neither needed a guess -- `BRA` is the
existing taken-branch timing (3 cycles, 4 across a page), and `STZ`'s modes are
`STA`'s with a constant source (3/4/4/5). `JMP (abs)` is in too, at the
W65C02S's **six** cycles rather than the NMOS part's five, with the pointer's
page incrementing correctly across `$xxFF` -- Table 4-1 gives the count and
Table 7-1 explains that the extra cycle *is* that fix. `monitor.s` keeps its
patched JSR/RTS trampoline, but only because the 6502 has no `JSR (indirect)`
at all; a jump is not a call.

Chasing that down turned up **three real bugs** in the model, all in which
address a dummy/penalty cycle drives. These spurious reads are inherent W65C02S
behaviour, not faults -- the silicon really does them; the faults were in where
the model put them. That matters on this board because a dummy read at the wrong
address decodes the wrong window a cycle early, moving `SRAM_CE#`/`FLASH_CE#`
and `Phi2Gen`'s stretch with it. It mattered more while the I/O registers were
still in zero page, where a spurious read could have a side effect -- and
working through exactly which spurious reads can reach zero page is what led to
[moving the I/O block out of it](#memory-map).

- **`abs,X`/`abs,Y` page-crossing penalty** -- Table 7-1's "Indexed addressing
  across page boundary" row: the NMOS 6502 does an *extra read of invalid
  address* (the un-carried one) where the W65C02S does an *extra read of last
  instruction byte*. The model did the NMOS thing.
- **`(zp),Y` page-crossing penalty** -- re-reads the *pointer's high byte in
  zero page* (`zp+1`), not an instruction byte. Table 7-1's phrase was written
  for the absolute-indexed modes, where the last address driven happens to be
  the last instruction byte; in this mode they diverge. This is the only dummy
  read in the model that lands in zero page, and together with `zp,X`'s dummy
  read of its un-indexed base it is the reason the I/O block now lives at
  `$0F00` instead: with the registers out of zero page, neither can reach one.
- **Taken branches** -- burn one cycle at the *following PC* (two if the target
  is on another page), never touching the target. The model drove the target
  address during the branch's last cycle, decoding the target's window a cycle
  early.

The datasheet covers only the first of those. The other two follow the
[`w65c02s` Rust crate](https://docs.rs/w65c02s/), whose bus traffic is verified
against real hardware via the 65test suite -- and which is trustworthy here
precisely because it agrees with the datasheet exactly on the case the datasheet
*does* document, and reproduces the `JMP (abs)` sequence inferred from Table 7-1
byte for byte. Each penalty cycle's actual bus address is now pinned by a test
that traces addresses, not just final effects.

Remaining simplifications in
`Cpu6502`/`SimSystem`, to revisit as more of the ISA gets added: no
interrupts (`IRQ`/`NMI`/`BRK`/`RTI`), no decimal (BCD) mode for `ADC`/`SBC`,
indexed/indirect addressing only covers `LDA`/`STA` so far (zero-page,X,
absolute,X/Y, `(zp),Y` -- add more opcodes against the same addressing-mode
helpers as firmware needs them; `(zp,X)` indexed-indirect isn't implemented
at all yet), no real 65C02 reset sequence (the model's `pc` is just set
directly rather than fetched from `$FFFC/$FFFD` -- `W65C02Cc65Spec` reads
that vector out of the binary itself, but doesn't yet make the CPU model
fetch it the way real hardware would), and `cpuResB` isn't waited on (the
real POR counter is ~2^20 clkRef ticks, not worth paying in every test).

## Firmware (cc65)

`firmware/w65c02/` holds cc65 (`ca65`/`ld65`, via `cl65`) sources that run ON
the W65C02 -- not the FPGA, and not synthesized. `ca65` supports full W65C02
mode natively, matching the real chip.

- `w65c02.cfg` -- linker config for the FPGA's power-on-reset default memory
  map (see [Memory map](#memory-map)): every firmware program here targets
  the single Flash boot page (window 15, `$F000`-`$FFFF`) as long as nothing
  rewrites the page table -- true bank-switched (overlay) targets, and a
  real cl65/C runtime (constructors, BSS/DATA init), are later steps -- this
  is assembly-only for now. All of zero page (`$0000`-`$00FF`) is
  general-purpose now that the I/O block has moved to `$0F00`; what the
  hardware does reserve is that whole page, which is why `RAM` stops at
  `$0EFF` instead of running on into window 1. `APP` (`$1000`-`$EFFF`) picks up
  from there as application program space -- page-table backed, so declared but
  deliberately not linked into by anything yet. `RAM` starts at `$0200`,
  leaving `$0100`-`$01FF` as the 65C02's own hardware stack page. `ROM` is filled to a full 4K image (`$F000`-`$FFFF`,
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
- `bootloader.s` + `ufm.cfg` + `bin2mif.py` -- the EPM570 board's UFM boot ROM,
  linked at `$FC00` with its own vectors and converted to the `.mif` Quartus
  compiles into the POF. See [Boot](#boot).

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
`Analog` connection through its own local `Analog` net, and drives `clkRef` by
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
| `I` | read the Flash chip's JEDEC software ID (manufacturer, device) -- the only *positive* test that a chip is present |
| `E bb` | erase Flash bank `bb` (one 4K page) -- see [Flash management](#flash-management-ecs) |
| `W ss dd` | write SRAM bank `ss`'s 4096 bytes into Flash bank `dd` -- erase `dd` first |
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

**Zero-page usage** (all of `$0000`-`$00FF` is general-purpose):
`STR_PTR` (2 bytes, argument to `print_string`), `ARG_ADDR` (2 bytes,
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

### Reading the Flash, and why `I` exists

Reading Flash *data* needs nothing special: the page table's bit 7 selects
Flash, so `P 1 80` points window 1 at Flash bank 0 and `M 1000` dumps it. The
glue logic already decodes `isFlash` and stretches PHI2 to `highTicksSlow`
(`Phi2Gen`) for the slower part, so the access is correctly timed with no
firmware involvement.

What that *cannot* tell you is whether a chip is there at all. An erased
SST39xF040 reads `$FF` at every address, and so does an empty socket with
nothing driving the shared data bus -- `P 1 80` then `M 1000` showing sixteen
`$FF` bytes is exactly what both look like. The JEDEC software ID is the only
positive test available without already knowing what is programmed:

```
> I
flash id: BF B7
```

`$BF` is SST's manufacturer ID. `$B7` is the SST39SF040 (DS20005022 Table 2,
note 5) -- the part on the CoreEP4CE6 carrier. The SST39VF040 on the EPM570
board and the SST39LF040 on the EPM1270 report different device IDs, which this
project has deliberately **not** guessed: Microchip's download redirect refuses
automated fetches, so no datasheet for those parts has actually been read here.
`I` therefore prints the raw bytes rather than decoding them, which is both
honest and what you want on a bench. `SimMemory` takes the pair as constructor
parameters for the same reason, and its tests assert the mechanism rather than a
magic number.

Three writes enter Product Identification mode (`$AA`->`$5555`, `$55`->`$2AAA`,
`$90`->`$5555`) and an `$F0` write to any address leaves it. The mode is
chip-**wide**, exactly like an erase: once entered, every Flash read returns an
ID byte, including the monitor's own instruction fetches on a board where it
runs from Flash (window 15). So the entry write, both reads and the exit all run
from `id_stub`, a 31-byte position-independent routine copied into RAM, for the
same reason `E`'s trigger and poll loop do. Only the first two unlock writes can
run in place, because the chip is still in normal Read mode until the third.

### The CoreEP4CE6's Flash is the 5V part

Confirmed on hardware, 2026-12-07, with the Flash socket **populated**:

```
> I
flash id: BF B7          <- SST manufacturer $BF, SST39SF040 $B7
> P 1 80
window 1 -> {Flash, bank 0}
> M 1000
1000: FF FF FF FF FF FF FF FF FF FF FF FF FF FF FF FF
> M 1FF0
1FF0: FF FF FF FF FF FF FF FF FF FF FF FF FF FF FF FF
```

Those two ID bytes are the whole proof, and they establish a lot at once: the
chip is fitted; the FPGA's 3.3V drive clocks a three-write command sequence into
its TTL inputs correctly; the Flash's ~5V drive onto the shared bus is read back
correctly by the Cyclone; the bank-override register really does reach physical
`$5555`/`$2AAA`; and `id_stub` runs correctly from RAM. Neither a floating bus
nor an empty socket could produce `BF B7`.

The chip is **blank** -- and the dumps reading `$FF` rather than alternating
`BF B7` is the self-check that `I` left Product Identification mode cleanly.

This is also what made the rest possible: with a readable Flash, bank 0 could be
provisioned and the board switched to the *Flash-probing* boot ROM, so it now
exercises the EPM570's real boot path instead of standing in for it. The
`-DNOFLASH=1` variant remains built and remains correct for a board with an
empty socket -- the probing variant degrades to the same behaviour anyway, since
an erased chip reads `$FF`/`$FF` at the vector and falls through to the loader.

The three boards fit three different members of the same family, and the test
bed is the odd one out:

| board | part | VDD range | socket fed |
|---|---|---|---|
| `epm570t100c5` (primary) | SST39**VF**040 | 2.7-3.6V | 3V3 |
| `epm1270t144c5` | SST39**LF**040-55 | 3.0-3.6V | 3V3 |
| `coreep4ce6` | SST39**SF**040-70 | **4.5-5.5V** | **5V** (`U3.32` -> the barrel jack) |

Only one direction of that is a problem, and it is not the one that looks
alarming. The SST39SF040's inputs are **TTL-level**: `VIL` 0.8V max, `VIH` 2.0V
min (`VIHC` = `VDD`-0.3 appears only in the CMOS standby-current spec, and is
not needed for function). So the FPGA driving 3.3V into a 5V-powered Flash is
comfortably **in spec** -- unlike the MCP2221A's ratiometric 0.8x`VDD`
threshold, this part does not care what `VDD` is. Reads and command sequences
both work.

The reverse direction is the out-of-spec one: when the Flash drives the shared
`CPU_D0..7`, it swings to ~5V into the 3.3V 65C02 (U2), the 3.3V AS6C4008 (U4)
and the Cyclone IV's 3.3V VCCIO, all of which clamp to their own supply with the
current limited only by the Flash's output drive. It is survivable and has
evidently been survived, but it is the reason the product boards use the VF/LF
part. Note the SF part cannot simply be run at 3.3V -- its range starts at 4.5V.

So there are two coherent configurations. Leave it as built and the Flash reads
correctly today, at the cost of 5V excursions on the bus during Flash reads.
Or fit an SST39VF040 and move `U3.32` from the 5V net to 3V3 -- one cut and one
link on a through-hole board -- which puts both directions in spec and makes the
test bed match the primary board, which is the point of a test bed.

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

**Verified on hardware, 2026-12-07** -- on a real SST39SF040, with the monitor
booted out of Flash rather than serial-loaded, which is what finally exercised
the RAM-resident `erase_stub`:

```
> P F
window 15 -> {Flash, bank 0}     <- the monitor is executing from Flash
> M 1000
1000: A2 FF 9A 4C 06 F0 A9 20 8D 28 02 A9 60 8D 2B 02
> S F 0F                          <- shadow window 15 into SRAM bank 15
> P F
window 15 -> {SRAM, bank 15}     <- the monitor now runs from RAM
> E 00
erasing...
> M 1000
1000: FF FF FF FF FF FF FF FF FF FF FF FF FF FF FF FF
> I
flash id: BF B7
```

Note the `S` first, and why it is not optional: bank 0 is the only bank with
content, so it is the only decisive erase target -- and it is also where the
monitor is executing from. Shadowing window 15 into SRAM bank 15 (spare in the
default map) moves the running code to RAM so the Flash underneath it can be
erased safely. That is exactly what the shadow command's header says it is for,
and this was its first use on hardware. **The monitor cannot erase the bank it is
executing from**; `S` is the way round that, not a workaround.

Erasing destroys the boot image, so recovery matters: re-running
`provisionFlashCoreEp4ce6` restored bank 0 and the board booted from Flash
again, making the whole provision -> boot -> shadow -> erase -> re-provision
cycle repeatable.

### `W`: programming Flash from the monitor

`W ss dd` writes SRAM bank `ss`'s 4096 bytes into Flash bank `dd` -- the inverse
of `C`, and the piece that was missing. With it an image loaded over serial into
SRAM can be burned into Flash from the monitor itself, with no `BootstrapTop`
bitstream and no Quartus compile.

It programs only; it does **not** erase first. That is deliberate rather than
lazy: programming can only clear bits (1 -> 0), so writing over un-erased content
silently ANDs the two together and yields neither. Run `E dd` first. Keeping them
separate also keeps the erase hazard where it belongs -- see below.

Per byte, skipping any source byte already `$FF` (nothing to clear, so nothing to
do -- the same optimisation `BootstrapTop` makes): the four-write JEDEC program
sequence (`$AA`->`$5555`, `$55`->`$2AAA`, `$A0`->`$5555`, data->target), then
`DQ7` polling, then a read-back compare that aborts with the failing address
rather than reporting success over bad Flash. The poll compares `DQ7` against
*that byte's own* bit 7, not erase's "wait for 1" shortcut, which does not
generalise: a byte with bit 7 clear -- `$7F`, `$00` -- would hang forever waiting
for a 1.

Only the data write and the poll live in RAM (`prog_stub`, 11 bytes), not the
whole sequence. The chip goes busy chip-wide on the *fourth* write, so the three
unlock writes before it can be fetched from Flash normally, and by the time the
stub returns the chip is idle again. Same reasoning as `E`'s `erase_stub`, just a
different boundary.

**Verified on hardware by having the monitor update itself.** The board was
booting the old monitor out of Flash, so `L` pre-empted that during the boot
ROM's listen window, the new image was loaded into SRAM over serial, and then:

```
> P F
window 15 -> {SRAM, bank 15}     <- running from RAM, so Flash is free
> E 00
erasing...
> M 1000
1000: FF FF FF FF FF FF FF FF FF FF FF FF FF FF FF FF
> W 0F 00
writing...
> M 1000
1000: A2 FF 9A 4C 06 F0 A9 20 8D 28 02 A9 60 8D 2B 02   <- matches monitor.bin
```

Reconfiguring to reset then booted the image the monitor had just written, and
that image was proved to be the new one by using `W` *from* it -- a command the
old build does not have, which would have answered `?`:

```
> P F
window 15 -> {Flash, bank 0}
> C 00 0E
> W 0E 01
writing...
> P 1 81
window 1 -> {Flash, bank 1}
> M 1000
1000: A2 FF 9A 4C 06 F0 A9 20 8D 28 02 A9 60 8D 2B 02
> M 1FF0
1FF0: FF FF FF FF FF FF FF FF FF FF 00 F0 00 F0 00 F0   <- vectors intact
```

Both banks match `monitor.bin` head and tail, vectors included. So the board can
now update its own Flash end to end, and `BootstrapTop` is only needed to get the
*first* image onto a blank chip.

#### `D` cannot program Flash, and says nothing about it

Worth knowing before it wastes an afternoon: `D` into a Flash-mapped window is a
**silent no-op**. `D` does a plain `STA`, and a plain write is not a program
operation -- the chip reads it as an unrecognised command byte, resets its
internal sequence state to idle, and leaves storage alone. `D` prints no error,
so the deposit looks like it worked and a following `M` shows the old content.
Confirmed on hardware, against an SRAM control to rule out anything else:

```
> P 1 82
window 1 -> {Flash, bank 2}
> D 1000 42 43 44
> M 1000
1000: FF FF FF FF FF FF FF FF FF FF FF FF FF FF FF FF   <- nothing happened
> I
flash id: BF B7                                          <- chip is fine
> P 1 01
window 1 -> {SRAM, bank 1}
> D 1000 42 43 44
> M 1000
1000: 42 43 44 8F 7B CA C6 A6 86 2F A3 AF AA 2A AF 8A   <- SRAM: it sticks
```

(The bytes after the deposit in that last dump are uninitialised SRAM garbage --
the real power-up state `SimMemory` notes it does not model, since it zero-fills
instead.)

`W` is the way to write Flash. `S` is the way to make a Flash-mapped window
genuinely depositable: shadow it into SRAM first, after which `D` through it
behaves normally -- which is what the `D 8000 EA` assertion at the end of
`W65C02FlashCommandsSpec` is checking.

Nothing currently stops a `D` at a Flash-mapped address. A guard is possible and
cheap -- the target window is the address's high nibble, so its page-table entry
is `$0F10 + window` and bit 7 says Flash -- but it would change the behaviour of
a working command, so it is noted here rather than assumed.

**Hazard, shared with `E` and not guarded against in either**: neither command
can safely target the Flash bank the monitor is itself executing from (window
15's bank, on a board that boots from Flash). `E` on it destroys the running code
outright; `W` on it corrupts it. `S` first -- shadow window 15 into a spare SRAM
bank -- moves the running code to RAM and makes both safe. That is what `S` is
for, and the documented route rather than a workaround. Note that the
self-update above sidesteps it differently: the serial loader had already left
the monitor running from SRAM bank 15.

Two real, non-obvious problems came up building this, both worth knowing if
this ever needs touching again:

- **Neither unlock address is reachable through any window by default**
  (only window 15 is Flash by default at all, and it's bank 0, not bank 2
  or 5), and no *fixed* window convention would reach them robustly either,
  since any window can get remapped away later by other firmware. Solved
  with hardware: the Flash bank-override register at `$0F02` (see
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

## Boot

On the EPM570 board the CPU's reset vector comes out of the CPLD itself. While
`$0F03` bit 0 is set -- its power-up state -- reads of `$FC00`-`$FFFF` are served
from the **UFM boot ROM** (1KB, compiled into the POF from `bootloader.mif`)
instead of whatever window 15 maps to, so a board with completely blank Flash
still boots. The overlay sits *above* the page table: it consumes no page-table
entry and leaves the default map untouched. Writes into the window are dropped
while it is active.

`firmware/w65c02/bootloader.s` (144 bytes of the 1KB) then decides what happens:

1. **Listen ~130ms for the host** to ask for the loader by sending `L`. This is
   the recovery path, and it is why a blank-Flash check alone isn't enough: a
   board whose Flash contains a valid-but-broken image can still be rescued.
2. **Otherwise check Flash bank 0 for a reset vector**, read through window 1 at
   `$1FFC`/`$1FFD` -- not `$FFFC`, which the overlay is currently shadowing.
   Both bytes `$FF` means an erased chip with nothing to boot, so it falls into
   the loader anyway.
3. **Hand over**: patch a trampoline in window 0 (always SRAM) with whichever
   vector won, clear the overlay, and jump. The trampoline has to live outside
   `$FC00`-`$FFFF`, because clearing the overlay pulls the instruction stream out
   from under anything still executing there.

The loader itself acknowledges with `K` and then takes `PAGES * 256` raw bytes --
deliberately the artifact the build already produces, since `w65c02.cfg` links
every program as a full 4096-byte image padded to `$FFFF`. That means a loaded
program lands in the **boot page** (window 15), exactly where a Flash-resident
one would, so the two paths share one link layout. A program too big for 4K is
the case `APP` exists for: the loader would have to fill several banks and map
the windows to match, which is a change to `bootloader.s` rather than to the
hardware. They arrive through
window 1 pointed at SRAM bank 15 (spare in the default map), not through window
15 directly, because the overlay would otherwise swallow the top 1KB of the image
including its vectors. Then window 15 is repointed at that bank and the same
handover runs.

Reading the UFM is the one access whose latency isn't a fixed number of ticks:
it is a serial block on its own oscillator, so a 16-bit word read takes ~3.2us at
the 5MHz oscillator setting -- ~200 reference ticks, and not a deterministic
count. So `Phi2Gen` holds PHI2 HIGH for a boot-ROM read until `ufmReady` comes
back and only then runs its `ufmTailTicks` tDSR tail. That is legal because the
W65C02S is fully static, with no maximum PHI2 high time; it is the same mechanism
as the Flash stretch, handshaked instead of counted. `UfmBootRom` does one word
read per byte fetched -- the word cache that would have halved that cost was ~25
LEs the device didn't have.

`W65C02BootSpec` runs the real assembled binary through `Cpu6502` against the
real glue logic with that latency modelled, and covers all three things that can
go wrong: handing over to a Flash image placed *inside* the overlay window (so
reaching it proves the overlay really cleared), the full blank-Flash -> load ->
map -> handover path, and -- streaming bytes back-to-back at 115200 with the real
~3.2us-per-word latency -- the receive loop's ~42us-against-87us margin, which
would show up as dropped bytes if it were wrong.

Build the ROM image with:

```
cd firmware/w65c02
cl65 -t none -C ufm.cfg --cpu 65C02 -o bootloader.bin bootloader.s
python3 bin2mif.py bootloader.bin ../../boards/epm570t100c5/bootloader.mif
```

`PAGES` and `LISTEN` are overridable via `ca65 -D` (that is how the boot spec
keeps a simulated boot down to seconds); the hardware build uses the defaults.

### Loading over serial from a host

`tools/w65c02load.py` is the host end of that protocol -- standard library only,
no pyserial, for the same reason as `bin2mif.py`. It waits for `K`, sends the
4096-byte image the build already produces, and can then drive the monitor:

```
cd firmware/w65c02
cl65 -t none -C w65c02.cfg --cpu 65C02 -o /tmp/monitor.bin crt0.s monitor.s
cd ../.. && tools/w65c02load.py /tmp/monitor.bin -p /dev/ttyACM0 -c "M 1000"
```

It waits up to `-t` seconds for `K`, so the sequence is to start it and *then*
reset the board -- reconfiguring the FPGA does that, which makes
`quartus_pgm` and this tool compose into one bring-up step. `--listen` spams `L`
to pre-empt a bootable Flash image, and is opt-in because a second `L` still in
flight when the loader starts becomes payload byte 0 and shifts the whole image
by one.

One asymmetry is worth knowing, because the first time it looks like a bug:
**the image transfers at full line rate, but monitor commands have to be paced.**
The loader's receive loop does not echo, so it has the whole 87us between bytes
to store one, and 4096 bytes arrive without a single retry (measured: 0.39s,
103.8 kbit/s, exactly 8N1's 10 bits per byte). The monitor *does* echo every
character, and a blocking echo on a UART with no FIFO occupies a full character
time -- so at line rate every character is a coin flip, seen as a command losing
its tail and merging with the next one. Hence `--char-delay`, 3ms by default:
the monitor's input path is built for a person typing, so the host types.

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

Real-hardware flow, **verified on the CoreEP4CE6** (2026-12-07) against a real
SST39SF040 -- `sbt fitBootstrapCoreEp4ce6 provisionFlashCoreEp4ce6`, then
`sbt fitCoreEp4ce6 programCoreEp4ce6`:

1. JTAG-load `BootstrapTop`'s `.sof` as **volatile SRAM configuration**
   (not persistent programming).
2. It erases Flash bank 0 and programs it with the baked-in image, then
   asserts `done` (or `error` if a byte fails its read-back verify).
3. Reconfigure the FPGA back to the normal, already-persistently-programmed
   `W65C02GlueTop` image and reset. The W65C02 then boots normally via
   `$FFFC/$FFFD`, exactly as designed in [Memory map](#memory-map) -- no
   different from any other power-on.

#### The WE# bug this found, and why simulation could not

The first real run left the Flash completely blank. `io.weN` was driven from
`isWrite`, which is asserted for an entire bus cycle -- so across the erase
sequence's six back-to-back write states **WE# never went high**. The chip
latches the address on WE#'s falling edge and the data on its rising edge, and
the datasheet's own Data#-Polling description counts command bytes by "the
rising edge of the fourth/sixth WE# pulse": one continuous assertion is *one*
write, so the entire command sequence was silently discarded. WE# now pulses per
cycle -- low for ticks 1-4 (80ns against `TWP`'s 40ns minimum), high for tick 5
plus the next cycle's tick 0 (40ns against `TWPH`'s 30ns) -- with address and
data held stable across the whole 120ns, so `TAS`/`TAH`/`TDS`/`TDH` all have
room.

`BootstrapTopSpec` passed throughout, and that is worth being precise about
rather than calling it a missing assertion. It detects bus cycles via the
synthetic `cycleStart` signal and synthesizes one `SimMemory.write` per detected
cycle, which models the DUT's *intent* -- six logical writes and one long WE#
assertion are indistinguishable at that level of abstraction. The fix therefore
came with a test that watches the physical waveform instead: at least six
separate WE# pulses, every low pulse >= `TWP`, every gap between them >=
`TWPH`. It fails against the old RTL. (The older test also had to stop
classifying cycles by `!weN`, since WE# is now high at tick 0 when `cycleStart`
fires; it peeks the DUT's own `isWrite` intent, tagged `simPublic` for the same
reason `dataOut` already was.)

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
analysis under the default single-clkRef-period assumption (-0.811ns, then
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

## CPU_RDY

`RDY` is bidirectional on the W65C02S -- the CPU pulls it low itself while
executing `WAI` -- so the design has **no `cpuRdy` port at all**. Driving it
push-pull (as it used to) meant the CPU and the CPLD would fight over the net the
first time firmware executed a `WAI`. On the EPM570 board the pin is reserved as
a tri-stated input (`RESERVE_PIN` in the `.qsf`) and R11 (10K to 3V3) holds it
high. MAX II has no per-pin open-drain assignment, so if the CPLD ever needs to
*stall* the CPU rather than just not obstruct it, that means a tri-state output
in the HDL plus `AUTO_OPEN_DRAIN_PINS` -- not a pin setting.

## Open items

- ~~**The bootstrap flow itself is unverified beyond simulation**~~ -- **done**,
  2026-12-07, on the CoreEP4CE6 against a real SST39SF040. The whole flow ran:
  volatile `.sof` load, erase+program of bank 0, reconfigure back to the normal
  image, and an unassisted boot out of Flash. It took one real RTL fix that
  simulation structurally could not catch -- see
  [Bootstrap](#bootstrap-flash-provisioning). The flow is still unexercised
  against the SST39**VF**040 specifically, and on the MAX10/MAX II boards.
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
  `cpuD`) at ~16.5ns worst-case slow-85C, comfortably inside a clkRef tick, but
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
  assignment -- neither MAX 10 netlist gives a `C8G`/`I7G`/etc. suffix, just
  `10M02SCE144` / `10M04SCE144`, so both those `.qsf`s use a `C8G` placeholder.
  The EPM570 board has no such guess: its `.qsf` targets the C5, the slowest
  grade, which is also the only one obtainable (its netlist BOM still lists the
  C3 -- that needs reconciling).
- **The `altufm_parallel` blackbox wiring in `UfmBootRom.scala` is unproven.**
  It follows the megafunction's documented interface and Quartus elaborates it
  (UFM 1/1, and it models the oscillator at 5.5MHz, confirming the 5MHz setting
  took), but Verilator can't run it -- the simulation uses `SimUfmWordPort`
  instead. What the boot tests prove is the CPU-visible protocol and the
  firmware, not that blackbox. Validating it needs Quartus's own simulation
  models or real hardware.
