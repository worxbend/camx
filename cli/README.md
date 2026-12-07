# camx

Operator CLI for a CAMX camera. One-shot commands print and exit. `tui` is the keyboard pilot. The native binary is `out/app/nativeImage.dest/native-executable` (60,688,800 bytes, GraalVM `--no-fallback`).

Run it from `cli/` so token lookup can walk up to the repo.

## Install

Linux amd64 or arm64, glibc 2.39 or newer. The release files are `camx-<tag>-linux-amd64.tar.gz` and `camx-<tag>-linux-arm64.tar.gz`. The script checks `SHA256SUMS`, extracts the one `camx` binary, and installs `$HOME/.local/bin/camx`.

```
curl --proto '=https' --tlsv1.2 -sSfL \
  https://github.com/worxbend/camx/releases/latest/download/install.sh | bash
```

Read `cli/scripts/install.sh` before you pipe it. Other systems use the build steps below. A GitHub release cut before this installer has no `install.sh` asset.

## Token

The process loads the token. There is no `--token` flag. `CAMX_TOKEN` wins. An empty value is absent. Otherwise the process walks from the working directory to parents and reads `firmware/include/credentials.h`. Do not put the token on a command line, in a log, or in this file.

Missing token exits 5: `camx: no API token. Set CAMX_TOKEN or firmware/include/credentials.h.` An unreadable file exits 5 and names the path and the exception class only.

## Real camera

`192.168.1.147` is read-only from this tool. The only allowed calls are `GET /api/state` and a UDP listen on port 47800. That is `state` and `discover`. Do not `arm`, `disarm`, `stop`, `jog`, `move`, `ref`, `set`, `motion`, or otherwise POST to that host. Mutating commands go to a fake camera on `127.0.0.1`.

## Commands

`camx --help` prints the synopsis and exits 0. `discover` listens on UDP 47800 and does not open HTTP. An empty scan prints `no camera heard on UDP 47800 in <n> s` and exits 0. A command that needs a host and finds none exits 5.

`state` and `config` read. `stop`, `disarm`, `ref`, `set`, `motion`, and `save` do one exchange and exit. They do not send a background STOP after success.

`arm` does one exchange and exits 0 when the camera accepts it. It prints one stderr line and does not heartbeat and does not send STOP:

```
camx: an armed camera latches STOP about 5 s after this process exits, because a one-shot process does not heartbeat and does not send STOP.
```

The camera latches STOP on its own about 5 s later.

`move`, `rel`, `center`, `go`, and `jog` do not POST. This process starts unowned and does not auto-arm. They print `Arm the motors from this client to move.` and exit 1.

`tui` runs on the main thread. With no TTY it prints the terminal error and exits 5. `q` and Ctrl+C quit the pilot. After the pilot returns, scope release sends one STOP when this process owns an armed camera or a jog is non-zero.

A signal during an exchange uses that same STOP path when owned or jogging, then exits 130 (SIGINT), 143 (SIGTERM), or 129 (SIGHUP).

| Status | Meaning |
| --- | --- |
| 0 | accepted |
| 1 | camera refused, or a motion verb while unowned |
| 2 | usage |
| 3 | timeout or unreachable |
| 4 | unauthorized |
| 5 | token, unreadable credentials, bad address, no camera, or no terminal |

## Build

From `cli/`:

```
./mill __.compile
./mill <module>.test
./mill __.fix --check
./mill mill.scalalib.scalafmt.ScalafmtModule/checkFormatAll __.sources
./mill app.nativeImage
```

`<module>` is `core`, `io`, `cmd`, or `tui`. `app` has no test module. `app.nativeImage` builds with `--no-fallback`.
