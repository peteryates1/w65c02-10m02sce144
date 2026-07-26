package glue.sim

import java.io.{File, FileInputStream, FileOutputStream}
import scala.sys.process._

// Creates a linked pair of Linux PTYs via `socat` (one for our own byte-level read/write, one
// for a real terminal program to connect to), so a simulated UART can be driven interactively.
// PTYs are byte-oriented -- socat itself does no serial-protocol emulation, that's UartBridge's
// job, bit-banging real start/data/stop-bit timing onto the DUT's actual rxd/txd pins.
class UartPty(oursPath: String, theirsPath: String) {
  private var socatProcess: Process = _

  /** Starts socat and waits for both PTY symlinks to exist, then opens our end for byte-level
    * read/write. `theirsPath` is what a real terminal program should connect to. */
  def start(): (FileInputStream, FileOutputStream) = {
    val cmd = Seq("socat", "-d", "-d",
      s"pty,raw,echo=0,link=$oursPath",
      s"pty,raw,echo=0,link=$theirsPath")
    socatProcess = Process(cmd).run()

    val deadlineMs = System.currentTimeMillis() + 5000
    while (!(new File(oursPath).exists() && new File(theirsPath).exists())) {
      if (System.currentTimeMillis() > deadlineMs) {
        throw new RuntimeException(s"socat did not create $oursPath / $theirsPath within 5s")
      }
      Thread.sleep(50)
    }
    Thread.sleep(200) // give socat a moment to finish opening both ends internally

    (new FileInputStream(oursPath), new FileOutputStream(oursPath))
  }

  def stop(): Unit = if (socatProcess != null) socatProcess.destroy()
}
