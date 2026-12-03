#!/usr/bin/env python3
"""Host side of the serial bootstrap protocol -- the counterpart to
firmware/w65c02/bootloader.s, which until now had no implementation outside the
simulation.

The protocol is deliberately tiny, because the receive loop running on the
W65C02 has to keep up with the line rate out of a boot ROM with no FIFO behind
it (see bootloader.s's timing note at rxbyte):

    board -> host   'K'          the loader is running, send the image
    host  -> board  4096 bytes   the image, raw, no length header and no framing

4096 bytes is not a parameter: firmware/w65c02/w65c02.cfg links every program as
a full $F000-$FFFF image with `fill = yes`, so the artifact the build already
produces is exactly what goes down the wire, vectors included.

Requesting the loader (--listen): a board whose Flash holds a good image boots
it rather than entering the loader, so the host has to ask during the ~130ms
window after reset by sending 'L'. That is only needed where there is something
bootable to pre-empt; on a board assembled without Flash (the CoreEP4CE6 test
bed, built with -DNOFLASH=1) the firmware falls through to the loader every time
and --listen is unnecessary.

Known race in --listen, which is why it is opt-in: the UART has no FIFO, so a
second 'L' still in flight when the loader starts becomes payload byte 0 and
shifts the whole image by one. We poll for 'K' at 1ms granularity between
sends to keep that window small, but the clean way to use this tool is to have
it waiting before the board is reset.

No pyserial: termios configures the tty directly, keeping this runnable on a
bare Debian box with nothing installed, like bin2mif.py.
"""

import argparse
import os
import sys
import termios
import time

BAUD = termios.B115200
ACK = 0x4B          # 'K', loader -> host
MAGIC = b"L"        # host -> loader, "give me the loader"
IMAGE_SIZE = 4096   # fixed by w65c02.cfg's ROM region


def open_raw(path):
    """8N1, no flow control, no echo, fully non-blocking reads."""
    fd = os.open(path, os.O_RDWR | os.O_NOCTTY | os.O_NONBLOCK)
    a = termios.tcgetattr(fd)
    a[0] = 0                                              # iflag: no translation, no IXON
    a[1] = 0                                              # oflag: no post-processing
    a[2] = termios.CS8 | termios.CREAD | termios.CLOCAL   # 8 data bits, no modem control
    a[3] = 0                                              # lflag: raw, no echo
    a[4] = a[5] = BAUD
    a[6] = list(a[6])
    a[6][termios.VMIN] = 0
    a[6][termios.VTIME] = 0
    termios.tcsetattr(fd, termios.TCSANOW, a)
    termios.tcflush(fd, termios.TCIOFLUSH)
    return fd


def read_available(fd):
    try:
        return os.read(fd, 4096)
    except BlockingIOError:
        return b""


def wait_for_ack(fd, timeout, spam):
    """Wait for 'K'. Returns (ok, bytes_seen_before_ack)."""
    deadline = time.monotonic() + timeout
    seen = bytearray()
    next_spam = 0.0
    while time.monotonic() < deadline:
        if spam and time.monotonic() >= next_spam:
            os.write(fd, MAGIC)
            next_spam = time.monotonic() + 0.010
        chunk = read_available(fd)
        if chunk:
            seen += chunk
            if ACK in chunk:
                return True, bytes(seen)
        time.sleep(0.001)
    return False, bytes(seen)


def send_image(fd, data):
    """Write the image, honouring partial writes. No flow control is involved:
    the firmware's receive loop is fast enough by design, not by handshake."""
    sent = 0
    while sent < len(data):
        try:
            sent += os.write(fd, data[sent:sent + 256])
        except BlockingIOError:
            time.sleep(0.001)
    termios.tcdrain(fd)
    return sent


def send_command(fd, text, timeout=3.0, char_delay=0.003):
    """Send one CR-terminated monitor command and read back to the next prompt.
    The monitor echoes what it receives, so the returned transcript shows both
    sides -- which is the point when the thing being tested is whether the RX
    path works at all.

    Characters are paced rather than written as one burst, and that is not
    politeness: the monitor echoes each received character, a blocking write on
    a UART with no FIFO costs a full character time (87us at 115200), and the
    next character arrives 87us later. At line rate every character is a
    coin flip, observed as a command losing its tail and merging with the next
    one. The monitor's input path is built for a person typing, so the host
    types. The loader's path is different and deliberately so: it does not echo,
    which is why send_image can push 4096 bytes at full rate without loss."""
    for ch in text.encode("latin-1") + b"\r":
        os.write(fd, bytes([ch]))
        termios.tcdrain(fd)
        time.sleep(char_delay)
    deadline = time.monotonic() + timeout
    out = bytearray()
    while time.monotonic() < deadline:
        chunk = read_available(fd)
        if chunk:
            out += chunk
            if out.endswith(b"> "):   # back at the prompt: command complete
                break
        else:
            time.sleep(0.002)
    return out.decode("latin-1")


def relay(fd, seconds):
    """Print whatever the board says after handover, decoded loosely -- a banner
    is text but a crashed CPU can emit anything."""
    deadline = time.monotonic() + seconds
    out = bytearray()
    while time.monotonic() < deadline:
        chunk = read_available(fd)
        if chunk:
            out += chunk
            sys.stdout.write(chunk.decode("latin-1"))
            sys.stdout.flush()
        else:
            time.sleep(0.005)
    return bytes(out)


def main():
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("image", help="4096-byte image from cl65 -C w65c02.cfg")
    ap.add_argument("-p", "--port", default="/dev/ttyACM0")
    ap.add_argument("-l", "--listen", action="store_true",
                    help="send 'L' to pre-empt a bootable Flash image (see the race note above)")
    ap.add_argument("-t", "--timeout", type=float, default=30.0,
                    help="seconds to wait for 'K' (default 30; reset the board within it)")
    ap.add_argument("-m", "--monitor", type=float, default=3.0,
                    help="seconds to print output after handover (default 3)")
    ap.add_argument("--char-delay", type=float, default=0.003, metavar="SEC",
                    help="per-character pacing for --command (default 3ms); see send_command "
                         "on why command input cannot be sent at line rate")
    ap.add_argument("-c", "--command", action="append", metavar="CMD",
                    help="after handover, send this monitor command (CR added) and print the "
                         "reply; repeatable, run in order. Suppresses --monitor.")
    args = ap.parse_args()

    with open(args.image, "rb") as f:
        image = f.read()
    if len(image) != IMAGE_SIZE:
        sys.exit(f"{args.image}: expected {IMAGE_SIZE} bytes, got {len(image)} -- "
                 f"link with -C w65c02.cfg, which pads to $FFFF")

    fd = open_raw(args.port)
    try:
        print(f"waiting up to {args.timeout:g}s for the loader on {args.port} "
              f"({'sending L' if args.listen else 'reset the board now'}) ...")
        ok, seen = wait_for_ack(fd, args.timeout, args.listen)
        if not ok:
            sys.exit(f"no 'K' from the loader; saw {seen!r}")
        print(f"got 'K', sending {len(image)} bytes ...")
        t0 = time.monotonic()
        send_image(fd, image)
        dt = time.monotonic() - t0
        print(f"sent in {dt:.2f}s ({len(image) * 10 / dt / 1000:.1f} kbit/s incl. framing); "
              f"board output follows")
        print("-" * 60)
        if args.command:
            relay(fd, 1.0)                     # drain the banner first
            for cmd in args.command:
                sys.stdout.write(send_command(fd, cmd, char_delay=args.char_delay))
                sys.stdout.flush()
        else:
            relay(fd, args.monitor)
        print()
        print("-" * 60)
    finally:
        os.close(fd)


if __name__ == "__main__":
    main()
