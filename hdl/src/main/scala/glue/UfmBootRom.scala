package glue

import spinal.core._
import spinal.lib.BufferCC

// The MAX II User Flash Memory (UFM) as a byte-wide boot ROM.
//
// Why this exists: the MAX 10 "Compact" parts this project started on cannot pre-initialise any
// on-chip memory, so there was no way to hold boot code on the FPGA itself and a blank Flash
// needed a separate bootstrap bitstream to provision it (see commit 8deb5fe). The EPM570's UFM
// *is* programmed as part of the POF, so 1KB of genuinely non-volatile, JTAG-loaded boot code is
// available -- measured at 77 LEs for the read-only interface, against +819 LEs for the same 1KB
// left in logic.
//
// Shape of the thing: 8192 bits organised as 512 x 16, word-addressed, with no clock input --
// it is a serial-access block clocked by its own internal oscillator, and a read takes ~3.2us at
// the 5MHz oscillator setting (~89us at the 180kHz setting, which is why oscFrequency must stay
// at 5MHz). That is ~200 reference ticks and not a deterministic count, so the CPU-visible read
// is a handshake: Phi2Gen holds PHI2 HIGH until `ready` comes back (see its header comment).
//
// The front end holds no address register and no word cache, which is purely a size decision:
// caching the 16-bit word so sequential fetches paid the UFM latency only every other byte cost
// ~25 LEs in comparators and holding registers, and the design does not have 25 LEs to spare
// (578/570 with it, 553/570 without). So every byte read is a full word fetch, and `ready` is
// derived from the access itself: `read` is only asserted inside a HIGH phase for this window,
// so its falling edge between accesses is the natural point to invalidate. The cost is boot
// execution speed, which the loader's receive loop has margin for -- see bootloader.s.
abstract class UfmWordPort extends Component {
  val io = new Bundle {
    val addr  = in  UInt (9 bits)  // word address
    val start = in  Bool()         // one-cycle request pulse
    val word  = out Bits (16 bits) // valid during the `done` pulse only -- not registered here
    val done  = out Bool()         // one-cycle pulse
  }
}

// Altera's altufm_parallel megafunction (quartus/libraries/megafunctions/altufm_parallel.tdf),
// read-only. NOTE: this wiring follows the megafunction's documented interface but cannot be
// exercised by the Verilator-based test bench -- the sim build uses SimUfmWordPort instead, so
// what the simulation proves is the CPU-visible protocol and the boot firmware, NOT this
// blackbox. Validating this side needs either Quartus's own simulation models or real hardware.
// `lpmFile` is the .mif holding the ROM image, resolved relative to the Quartus project
// directory and compiled straight into the POF -- that is what makes this non-volatile without
// any separate provisioning step. Build it with firmware/w65c02/bin2mif.py.
class AltufmParallel(
    accessMode: String = "READ_ONLY",
    oscFrequency: Int = 5000000,
    lpmFile: String = "bootloader.mif"
) extends BlackBox {
  val io = new Bundle {
    val addr       = in  UInt (9 bits)
    val nread      = in  Bool()
    val nwrite     = in  Bool()
    val nerase     = in  Bool()
    val oscena     = in  Bool()
    val datain     = in  Bits (16 bits)
    val dataout    = out Bits (16 bits)
    val data_valid = out Bool()
    val nbusy      = out Bool()
    val osc        = out Bool()
  }
  noIoPrefix()

  addGeneric("access_mode", accessMode)
  addGeneric("lpm_file", lpmFile)
  addGeneric("osc_frequency", oscFrequency)
  addGeneric("width_address", 9)
  addGeneric("width_data", 16)
  addGeneric("width_ufm_address", 9)
  addGeneric("intended_device_family", "MAX II")
  addGeneric("lpm_type", "altufm_parallel")
  setDefinitionName("altufm_parallel")
}

class AlteraUfmWordPort extends UfmWordPort {
  val ufm = new AltufmParallel()
  ufm.io.addr   := io.addr
  ufm.io.datain := 0
  ufm.io.nwrite := True // read-only: never assert write or erase
  ufm.io.nerase := True
  ufm.io.oscena := True

  val reading = Reg(Bool()) init False
  when(io.start) { reading := True }
  ufm.io.nread := !reading

  // The UFM runs off its own oscillator, so data_valid is asynchronous to this clock domain and
  // has to be synchronised before it can be used as a control signal. `dataout` itself is left
  // unsynchronised on purpose: it is held stable by the megafunction for as long as data_valid
  // is asserted, and BufferCC puts two flip-flops (two clocks, >= 33ns at 60MHz) between the
  // real edge and the cycle this samples in, so the bus has long since settled.
  val validSync = BufferCC(ufm.io.data_valid, False)
  val validRise = validSync && !RegNext(validSync).init(False)
  when(validRise) { reading := False }

  // Passed through unregistered -- the consumer samples it on `done`, and BufferCC has already
  // put two clocks between the real data_valid edge and this cycle.
  io.word := ufm.io.dataout
  io.done := validRise
}

// Simulation stand-in: the real UFM contents behind the same handshake, with its latency
// modelled in reference-clock ticks rather than approximated away -- the point of the boot test
// is that the firmware copes with a multi-microsecond fetch, so a zero-latency ROM would prove
// nothing. `latencyTicks` defaults to a 60MHz tick count for the 5MHz oscillator's ~3.2us word
// read; tests that don't care can shorten it.
class SimUfmWordPort(words: Seq[Int], latencyTicks: Int = 192) extends UfmWordPort {
  require(words.length <= 512, s"UFM holds 512 words, got ${words.length}")
  require(latencyTicks >= 1, "latencyTicks must be >= 1")
  val padded = words.padTo(512, 0xFFFF) // erased UFM reads as all-ones
  val mem    = Mem(Bits(16 bits), initialContent = padded.map(w => B(w & 0xFFFF, 16 bits)))

  val addrReg = Reg(UInt(9 bits)) init 0
  val cnt     = Reg(UInt(log2Up(latencyTicks + 1) bits)) init 0
  val busy    = Reg(Bool()) init False
  val doneReg = Reg(Bool()) init False
  doneReg := False

  when(io.start) {
    addrReg := io.addr
    cnt     := latencyTicks
    busy    := True
  } elsewhen (busy) {
    when(cnt === 0) {
      doneReg := True
      busy    := False
    } otherwise {
      cnt := cnt - 1
    }
  }
  io.word := mem.readAsync(addrReg)
  io.done := doneReg
}

// Byte-wide front end, shared by both backends. One fetch per byte; see the header note on why
// there is no word cache.
class UfmBootRom(backend: => UfmWordPort) extends Component {
  val io = new Bundle {
    val addr  = in  UInt (10 bits) // byte address within the 1KB ROM
    val read  = in  Bool()         // held for the duration of an access
    val data  = out Bits (8 bits)
    val ready = out Bool()         // `data` is valid for `addr` right now
  }

  val port = backend
  port.io.addr := (io.addr >> 1).resize(9 bits)

  val valid = Reg(Bool()) init False
  val busy  = Reg(Bool()) init False
  val data  = Reg(Bits(8 bits)) init 0

  // One fetch per asserted `read`: start once, then sit on `valid` until the access ends and
  // `read` drops, which is what guarantees the next access re-fetches for its own address.
  port.io.start := io.read && !valid && !busy
  when(port.io.start) { busy := True }
  when(port.io.done) {
    data  := io.addr(0) ? port.io.word(15 downto 8) | port.io.word(7 downto 0)
    valid := True
    busy  := False
  }
  when(!io.read) {
    valid := False
    busy  := False
  }

  io.data  := data
  io.ready := valid
}
