# Design review: 6502-sbc-03 (EPM7160S + W65C02 + R6551 + W65C22)

An earlier 6502 SBC, built and used, then dropped. Reviewed 2026-12-08 from
`SCH_6502-sbc-03`, by parsing the schematic's own netlist (43 parts, 113 nets,
411 pins) rather than reading the drawing. The board is parked pending the
rework below.

**Why it was dropped, in one line:** programming the CPLD was intermittent --
"worked sometimes and failed more often than it worked" -- and the power
topology explains that completely. See *Intermittent ISP* below.

## Architecture

| part | role |
|---|---|
| U1 | EPM7160S, PLCC84 socket -- glue/MMU, 160 macrocells |
| U2 | W65C02S, PDIP-40 |
| U3 | SST39SF040, PDIP-32 -- 512KB Flash |
| U4 | AS6C4008, PDIP-32 -- 512KB SRAM |
| U5 | R6551 ACIA, DIP-28, 1.8432MHz crystal |
| U6 | MCP2221A, DIP-14 -- USB-UART bridge |
| U7 | W65C22 VIA, PDIP-40 |
| X2 | 50MHz oscillator -> GCLK1 (pin 83) |

CPU A0-A11 go directly to both memories; the CPLD supplies SMEM_A12-A18, so it
banks 4KB windows -- the same architecture as the current project. A12-A15 reach
only the CPU and the CPLD. All 5V, so there is no level shifting anywhere, which
is the one thing this board has over every 3.3V board in the tree.

## Intermittent ISP -- the reason it was abandoned

Three things compound, and all three are in the power path:

1. **No regulator at all.** `VCC` *is* VBUS. USB is specified down to 4.75V at
   the host and 4.40V at a bus-powered port, before cable, connector and trace
   drop. MAX7000S ISP needs VCC >= 4.75V for a commercial part, so the board can
   be out of ISP spec sitting idle.
2. **0.47uF of bulk capacitance** (C14, the only one). MAX7000S ISP runs internal
   charge pumps to write its EEPROM cells, drawing current in bursts that C14
   cannot hold the rail up through.
3. **The USB-Blaster level-shifts from P1 pin 4, which is `VCC`.** So when the
   rail sags during programming, the JTAG drive levels sag with it.

Both halves move together, and they move *during* the operation -- which is how
you get intermittency rather than a clean repeatable failure. A 1MHz-era design
on a bench supply would probably have been fine; USB power plus a 50MHz CPLD is
the worst case for this topology.

Current state (2026-12-08): powered from USB, Blaster attached, and the JTAG
chain reads completely empty -- `Captured IR after reset = ()` -- on both
Quartus 13.0.1 and 18.1.1. IDCODE lives in dedicated JTAG silicon on MAX7000S
and answers whenever the device is powered, independent of what is programmed in
it and of the security bit, so an empty capture points at power or connection,
not at a bad `.pof`. Nothing is locked out.

## Rework sheet

### Before USB goes near a PC

| # | action |
|---|---|
| 1 | Lift U6 pin 11 (`VUSB`) from `VCC` |
| 2 | Move C16 (0.33uF) to U6.11 -> GND; it is presently wired `VCC`->`GND` |

`VUSB` is the MCP2221A's internal 3.3V LDO *output* and the supply for its USB
transceiver. Tying it to 5V back-drives the regulator and runs the D+/D- drivers
from 5V into a host expecting 3.3V signalling. Both later boards in this project
get it right -- on each, VUSB's net has exactly two members, the pin and a cap:

| board | VUSB net members |
|---|---|
| 65c02-epm1270 | `C19.2`, `U5.11` |
| CoreEP4CE6 | `C8.2`, `U5.11` |
| **6502-sbc-03** | **`VCC` -- 45 pins** |

C16's value is already in the datasheet's 0.22-0.47uF window, so this looks like
one slipped wire rather than a misunderstanding.

### For the intermittency

| # | action | detail |
|---|---|---|
| 3 | 100uF electrolytic across `VCC`/`GND` | J2 or J4 takes it without surgery -- both are wired pin 1 = GND, pin 2 = VCC |
| 4 | 10uF as close as possible to U1 pins 3 and 43 | VCCINT; this is the one that matters during ISP |
| 5 | Regulated 5.1V on DC1, USB unplugged | removes the USB drop and the back-feed path together |
| 6 | Reseat the EPM7160S, clean the socket | intermittent + PLCC socket is a classic pairing |
| 7 | TCK below 6MHz | ribbon cable, no series termination |

### To stop ISP corrupting memory

| # | action | detail |
|---|---|---|
| 8 | 10k to VCC on `WE` | Flash pin 31 / SRAM pin 29 |
| 9 | 10k to VCC on `ROM_CE`, `RAM_CE` | Flash pin 22, SRAM pin 22 |

MAX7000S I/O are tri-stated during ISP and before the device is programmed at
all, so `WE#` and `CE#` float on both memories every time the CPLD is
programmed.

### To get a usable reset

| # | action | detail |
|---|---|---|
| 10 | 10k to VCC on GCLR | U1 pin 1 / J6 -- a floating active-low global clear on a 1-pin header |
| 11 | Lift U6 pin 4 (`RST`) from `CPU_RESET` | stops every CPU reset dropping the USB bridge |

Item 11 removes the only pull-up currently on `CPU_RESET` (the MCP2221A's
internal one), which makes item 10 load-bearing.

### Worth doing while in there

12. R2, R3: 1k -> 10k. Altera's figure; buys back JTAG low-level margin, and at
    1k the Blaster must sink 5mA to pull TMS/TDI low.
13. Power-source selection. `USB1.1` and `DC1.1` are the same net, so plugging
    both in back-feeds the host's USB port. `DC1.3` -- the jack's switched sleeve
    contact, currently marked no-connect -- is the pin that exists to break it.
    A Schottky in series with VBUS also works.
14. Shunt J8, or the power LED stays dark on a healthy board: LED1 is in series
    with R5 *and* J8.
15. `RDY` is bidirectional on the W65C02S (pulled low during `WAI`). If the CPLD
    drives it push-pull there is contention; it wants open-drain plus a pull-up.
    Same class of issue for `IRQB`/`NMIB`, which are CPLD-driven push-pull but
    exposed on J7 where a card would want to pull them low.

### Schematic-only fix

`ACIA0-CS`/`acia0-CS` and `ACIA0-nIRQ`/`acia0-nIRQ` differ only in case. The PCB
is correct -- EasyEDA's netlist check folded case when this was routed -- but
these are four distinct label strings today. Re-running the netlist or respinning
from this schematic is where the ACIA's chip select and interrupt silently
disconnect, and a floating CS0 against a hard-grounded `/CS1` means the 6551
intermittently driving the data bus. Normalise the case before any respin.

## Capacity: the EPM7160S cannot host the current glue

A MAX7000S macrocell holds one flip-flop, and the EPM7160S has 160. The current
design, measured:

| board | registers | LEs |
|---|---|---|
| EPM570T100C5 | -- | 522 / 570 (92%) |
| 10M02SCE144 | 236 | 444 |
| EP4CE6E22C8 | 229 | 421 |

236 registers does not fit in 160 macrocells, the page table alone is 15 x 8 =
120, and PLCC84 is the ceiling for MAX7000S so there is no bigger part to drop
in. MAX7000 also has no memory at all, so `BootRom` would have to be synthesised
into product-term logic, which is impractical at any size.

That cascades: no UFM, no room for a boot ROM, and the only in-system path to the
Flash is the ACIA. So the SST39SF040 has to arrive pre-programmed -- which is
easy now, because it is the same part in the same PDIP-32 as the CoreEP4CE6
board, and that board can erase and program it from the monitor (`E`, then `W`).
Burn it there, move the chip over.

One further ceiling: `CPU_PHI2` goes straight to the ACIA, so PHI2 is capped by
the 6551. An unsuffixed R6551 is the 1MHz part (R6551A is 2MHz) -- check the lid.
From 50MHz that is a divide by 50.

I/O budget, for the record: 56 general I/O used of 56 available (64 user I/O - 4
JTAG - 4 dedicated). Fully allocated, nothing over. Six go to J5, so there is
slack if needed.

## What is right

**The Flash/SRAM pinout difference is handled correctly** -- the classic way to
brick this exact chip pairing, avoided:

| pin | SST39SF040 | AS6C4008 | schematic |
|---|---|---|---|
| 3 | A15 | A14 | `U3.3`->`SMEM_A15`, `U4.31`->`SMEM_A15` |
| 29 | A14 | WE# | `U3.29`->`SMEM_A14`, `U4.3`->`SMEM_A14` |
| 31 | WE# | A15 | `U3.31`->`WE`, `U4.29`->`WE` |

Also verified correct: all four device pinouts pin-by-pin (W65C02S, W65C22,
R6551, both memories) with no errors; the Altera 10-pin JTAG order on P1 with
pull-ups on TDI/TMS and a pull-down on TCK; unused dedicated inputs OE1 and
OE2/GCLK2 tied to VCC rather than floating; `/CS1`, `/CTS`, `/DCD`, `/DSR` on the
ACIA and `CS2B` on the VIA all grounded; TX/RX crossed the right way between the
6551 and the bridge; and 15 deliberate no-connect markers, so the floating pins
that looked like oversights are intentional.

Every single-pin net in the design is either an explicit no-connect marker or the
CPLD's own NC pin -- except the four ACIA labels above.

The CPLD symbol is also right: pin 6 is drawn NC on both units and pins 39, 46
and 79 are omitted, which matches the EPM7160SLC84's four NC pins (84 - 16 power
- 4 NC = 64 user I/O).

The one marginal signal path is the same one chased on the CoreEP4CE6: the 6551's
TxD (VOH min 2.4V, TTL) into the MCP2221A's URX (VIH = 0.8 x VDD = 4.0V). Out of
spec on paper, works in practice, exactly as the current board demonstrates.

## Toolchain note

MAX7000S support ends at Quartus II 13.0sp1, installed at `/opt/altera/13`. The
`bin/` wrappers are broken there: the dispatch block only rewrites `CMD_NAME` to
a full path when it equals `jtagd`, so every other tool execs a bare name that is
not on `PATH`. Putting `bin/` on `PATH` to work around it makes the wrapper find
itself and recurse until the argument list overflows. Call the binaries directly:

```bash
export QUARTUS_ROOTDIR=/opt/altera/13/quartus
export LD_LIBRARY_PATH=$QUARTUS_ROOTDIR/linux64
$QUARTUS_ROOTDIR/linux64/jtagconfig -d
```

Only one `jtagd` can own the Blaster, so kill a stale one before switching
between 13 and 18.1 -- with `pkill -x jtagd`, not `pkill -f jtagd`, which matches
its own command line.

## First power-on, when the rework is done

1. Read the CPLD's lid. An EPM7160**E** has no JTAG ISP and P1 would be
   decorative. (Confirmed an S part is what is fitted.)
2. Items 1-2, then 8-10.
3. Pull U3 and U4 from their sockets. Regulated 5V, current-limited, barrel jack
   only, USB unplugged. Check the rail at P1 pin 4 -- that is what the Blaster
   sees -- and expect tens of mA for an erased CPLD with no clock activity.
4. JTAG the CPLD with the memories still out: this is when floating `WE#` bites.
5. Memories back in, Flash pre-programmed on the CoreEP4CE6 board.
6. USB last.
