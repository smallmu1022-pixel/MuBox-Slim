# MuBox Kernel Overlay (XHTTP removed)

The XHTTP client transport overlay was removed on 2027-01-01. The kernel
is now pure upstream sing-box, slimmed to six protocols by
`slim/kernel-slim.patch` only.

Remaining files here are placeholders so the existing CI workflow
overlay-copy and Go test steps keep running unchanged until the workflow
files are updated and this directory is deleted:
- `constant/v2ray.go`, `option/v2ray_transport.go`,
  `transport/v2ray/transport.go` are byte-identical copies of upstream
  sing-box v1.15.0-beta.8 (no XHTTP additions).
- `transport/v2rayxhttp/*.go` are empty `package v2rayxhttp` stubs,
  imported by nothing, not compiled into libbox.
