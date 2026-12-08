package glue.boards

import spinal.core._
import spinal.lib.com.uart._

// Bring-up bitstream for the MC68SEC000 + CoreEP4CE6 carrier (SCH_MC68SEC000-CoreEP4CE6). Its
// only job is to prove the three things that must be true before any 68k bus logic is worth
// writing: that this carrier's pin map is right, that UART1 works end to end, and that the
// 68SEC000 can be held safely quiescent while we find out. It deliberately contains NO bus
// interface -- no address decode, no /DTACK generation, no boot ROM. Same role BootstrapTop
// plays for the W65C02 boards: a separate top-level with its own .sof, not a mode switch.
//
// Why a probe first rather than going straight for the monitor: a 68k monitor on this board needs
// the pin map, the UART, the CPU clock, reset sequencing, /DTACK timing, an M9K boot ROM and the
// 68000 firmware itself all correct at once. This isolates the first three, which are the ones
// that are cheap to test and expensive to debug once buried under the rest.
//
// The CPU is held in reset for this component's entire life: /RESET and /HALT both low, which is
// also what the 68000 requires for a power-on reset (both asserted together, >=100ms). With both
// asserted the CPU tri-states its address and data buses, so those pins are left out of `io`
// entirely and the .qsf's RESERVE_ALL_UNUSED_PINS setting parks them safely.
//
// Signal-direction trap worth stating explicitly, because the schematic's net names invite
// getting it backwards: the UART nets are named from the CH340E's point of view. UART1_TxD is the
// BRIDGE's transmit pin, so it is an FPGA INPUT (this component's `rxd`), and UART1_RxD is the
// bridge's receive pin, so it is an FPGA OUTPUT (`txd`). The pin numbers also differ from the
// W65C02 carrier -- there txd is PIN_127, here PIN_127 is UART1_RTSb and txd is PIN_128 -- so the
// other board's .qsf cannot be copied for this.
class M68kProbeTop extends Component {
  val io = new Bundle {
    val clk50 = in Bool() // 50MHz, CoreEP4CE6's onboard oscillator on pin 23 (CLK0)

    // ---- MC68SEC000 (U1): held quiescent, so every one of these is a constant ----
    val cpuResetN = out Bool() // open-drain on the CPU; see the header note on rework
    val cpuHaltN  = out Bool()
    val cpuMode   = out Bool() // 1 = 16-bit data bus; must be stable before reset is released
    val cpuClk    = out Bool() // driven anyway: reset needs clocks to take effect
    val cpuDtackN = out Bool()
    val cpuBerrN  = out Bool()
    val cpuAvecN  = out Bool()
    val cpuIplN   = out Bits(3 bits)
    val cpuBgN    = out Bool()

    // ---- IS61WV25616 (U5): held deselected so nothing drives the shared data bus ----
    val sramCeN = out Bool()
    val sramOeN = out Bool()
    val sramWeN = out Bool()
    val sramUbN = out Bool()
    val sramLbN = out Bool()

    // ---- UART1 (U4, CH340E) -- see the header's direction note ----
    val rxd  = in  Bool() // net UART1_TxD, PIN_126: bridge TXD -> FPGA
    val txd  = out Bool() // net UART1_RxD, PIN_128: FPGA -> bridge RXD
    val ctsN = out Bool() // net UART1_CTSb, PIN_129: FPGA -> bridge CTS#

    // ---- status ----
    val led = out Bool() // net "115", PIN_115 -> R69 -> D69: heartbeat, visible with no terminal
  }
  noIoPrefix()

  val coreClock = ClockDomain(
    clock     = io.clk50,
    config    = ClockDomainConfig(clockEdge = RISING, resetKind = BOOT),
    frequency = ClockDomain.FixedFrequency(50 MHz)
  )

  val core = new ClockingArea(coreClock) {
    // ---- hold the CPU and the SRAM idle ----
    io.cpuResetN := False
    io.cpuHaltN  := False
    io.cpuMode   := True
    io.cpuDtackN := True
    io.cpuBerrN  := True
    io.cpuAvecN  := True
    io.cpuIplN   := B"111" // no interrupts pending
    io.cpuBgN    := True   // no bus grant
    io.sramCeN   := True
    io.sramOeN   := True
    io.sramWeN   := True
    io.sramUbN   := True
    io.sramLbN   := True

    // CTS# asserted (low) permanently: the CH340E reports it to the host as a modem status, and
    // leaving it deasserted is the sort of thing that makes a terminal look hung for no reason.
    io.ctsN := False

    // ---- CPU clock: 50MHz / 8 = 6.25MHz, 50% duty ----
    // Deliberately slow. The 68SEC000 will run far faster, but nothing here is timing-critical
    // and a slow bus is easier to probe once there IS a bus. Toggling every 4 ticks gives an
    // 8-tick period, which is exactly 50% duty -- the 68000 needs that, not just a frequency.
    val clkDiv    = Reg(UInt(2 bits)) init 0
    val cpuClkReg = Reg(Bool()) init False
    clkDiv := clkDiv + 1
    when(clkDiv === 3) { cpuClkReg := !cpuClkReg }
    io.cpuClk := cpuClkReg

    // ---- heartbeat: ~1.5Hz on D69 ----
    // The point of this is to separate "the bitstream is loaded and running" from "the UART
    // works", so a dead terminal is not ambiguous.
    val hbCount = Reg(UInt(25 bits)) init 0
    hbCount := hbCount + 1
    io.led := hbCount.msb

    // ---- UART1: 115200 8N1 ----
    // clockDividerWidth 8 rather than UartCtrlGenerics' default 20 for the same reason as
    // W65C02GlueTop: 50MHz / (115200 * 8 samples) = 54, which fits comfortably.
    val uartCtrl = new UartCtrl(UartCtrlGenerics(clockDividerWidth = 8))
    uartCtrl.io.config.setClockDivider(115200 Hz)
    uartCtrl.io.config.frame.dataLength := 7 // => 8 bits
    uartCtrl.io.config.frame.parity     := UartParityType.NONE
    uartCtrl.io.config.frame.stop       := UartStopType.ONE
    uartCtrl.io.writeBreak := False
    uartCtrl.io.uart.rxd := io.rxd
    io.txd := uartCtrl.io.uart.txd

    // TX holding register, not a one-tick pulse onto uartCtrl.io.write -- UartCtrlTx's `ready` is
    // not a level-sensitive Stream-ready and a pulse gets dropped. Same pattern, and the same
    // reasoning, as W65C02GlueTop's uartTxBusy.
    val txBusy = Reg(Bool()) init False
    val txData = Reg(Bits(8 bits)) init 0
    uartCtrl.io.write.valid   := txBusy
    uartCtrl.io.write.payload := txData
    when(uartCtrl.io.write.fire) { txBusy := False }

    // ---- banner once, then echo ----
    val bannerText  = "\r\nMC68SEC000 PROBE -- UART1 OK, CPU HELD IN RESET\r\nEcho: "
    val bannerBytes = bannerText.map(c => B(c.toInt, 8 bits))
    val bannerRom   = Mem(Bits(8 bits), bannerBytes)
    val bannerIdx   = Reg(UInt(log2Up(bannerText.length + 1) bits)) init 0
    val bannerDone  = bannerIdx === bannerText.length

    uartCtrl.io.read.ready := False
    when(!txBusy) {
      when(!bannerDone) {
        txData    := bannerRom.readAsync(bannerIdx.resized)
        txBusy    := True
        bannerIdx := bannerIdx + 1
      } otherwise {
        // Echo is the half that proves the FPGA's RX path, which the banner alone does not.
        when(uartCtrl.io.read.valid) {
          txData := uartCtrl.io.read.payload
          txBusy := True
          uartCtrl.io.read.ready := True
        }
      }
    }
  }
}

object M68kProbeTopVerilog extends App {
  SpinalConfig(mode = Verilog, targetDirectory = "boards/coreep4ce6-m68k-probe/generated")
    .generate(new M68kProbeTop)
}
