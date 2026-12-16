# multiprocess_os

Resident `wolin.os` kernel (`--os-kernel`) plus two disk-loaded `.wproc`
processes (`--os-proc`) linked at `$5000`:

| File | Role |
|---|---|
| `kernel.kt` | Resident kernel: allocates two REU banks, loads `APPA`/`APPB` via `osLoadProcessFromFile`, starts supervisor + both apps |
| `app_a.kt` | Process A: sends digits `1..5` on `sysSend` mailbox 1 |
| `app_b.kt` | Process B: receives with `sysRecv` and prints digits with `sysPrintCh` |
| `build.sh` | Builds `kernel.prg`, `app_a.prg`, `app_b.prg`, packs `disk.d64` with `c1541` |

Build and run:

```bash
sh examples/multiprocess_os/build.sh
x64sc -reu -reusize 512 -autostartprgmode 1 -8 examples/multiprocess_os/disk.d64 \
  -autostart examples/multiprocess_os/kernel.prg
```

`APPB` prints `12345` on the C64 screen, then both processes exit and their
REU banks are released back to the kernel allocator.
