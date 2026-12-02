package glue

import spinal.core._

// The CPU's boot ROM: 1KB, byte-addressed, behind a ready handshake.
//
// The handshake is the whole reason two very different backends can share one overlay. The
// EPM570 board's UFM (UfmBootRom) is a serial block on its own oscillator whose word read takes
// ~3.2us -- roughly 200 reference ticks, and not a deterministic count. The CoreEP4CE6 test
// bed's M9K (BramBootRom) answers in a cycle. Phi2Gen holds PHI2 HIGH until `ready` comes back
// either way, so the boot window is exactly as long as the backend needs and no longer; see its
// header. Nothing above this interface knows which one it is talking to.
abstract class BootRom extends Component {
  val io = new Bundle {
    val addr  = in  UInt (10 bits) // byte address within the 1KB ROM
    val read  = in  Bool()         // held for the duration of an access
    val data  = out Bits (8 bits)
    val ready = out Bool()         // `data` is valid for `addr` right now
  }
}

// On-chip M9K boot ROM, for boards whose FPGA can initialise memory from the programming file.
// Cyclone IV can; the MAX 10 "Compact" parts this project started on could not, which is the
// whole reason the EPM570's UFM exists (commit 8deb5fe). Where the UFM needs a .mif compiled
// into the POF, this image is a generation-time input baked straight into the RTL, so there is no
// provisioning step at all -- which is what makes the EP4CE6 carrier usable with its Flash
// socket empty.
//
// Timing: an M9K read is synchronous, so `data` is valid the cycle after `addr` is presented.
// That is why `ready` is `read` delayed by one cycle rather than asserted immediately. It relies
// on the address being stable for as long as `read` is asserted, which the overlay guarantees --
// `read` is only asserted inside a HIGH phase, by which point the CPU has long since settled the
// address (tADS elapsed during the LOW phase).
class BramBootRom(bytes: Seq[Int]) extends BootRom {
  require(bytes.length == 1024, s"boot ROM image must be 1KB, got ${bytes.length} bytes")

  val mem = Mem(Bits(8 bits), initialContent = bytes.map(b => B(b & 0xFF, 8 bits)))

  val fetched = mem.readSync(io.addr)
  val readD1  = RegNext(io.read) init False

  io.data  := fetched
  io.ready := readD1 && io.read
}
