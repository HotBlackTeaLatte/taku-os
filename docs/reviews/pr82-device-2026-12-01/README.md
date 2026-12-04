# PR #82 isolated Android acceptance

Tested source `c4878cf1` on 2026-12-01. A fresh Android 16 (API 36) ARM64 AVD
booted from the SDK `userdebug/test-keys` factory image with new userdata and no
accounts. Verified boot and global SELinux both reported `enforcing` / `Enforcing`.
The broker and its video child used the development root `u:r:su:s0` domain.
Existing SDK files were preserved. Candidate system files were staged at their
production paths in temporary overlays.

| Check | Observed result |
| --- | --- |
| Signature-checked Notebook reference | A platform-signed instrumentation probe saved a synthetic PNG through the production Notebook Store. The production `reference` call returned the exact saved image URI. The pinned `org.agentos.agent` APK then opened that URI in its own process as UID 10151. The 3,187-byte read matched the saved SHA-256 `1fd9835e0877a1b9006b03b524c249fb97b72d2d6d8b398ac3148d2ae3cc3234`. `notebook_recall` returned the same entry and a 436×272 preview. |
| Video worker | The production `notebook_read_video` tool launched its `app_process` worker, fetched a 725,693-byte MP4 from the public [NASA post](https://x.com/NASA/status/1736900843813605759), and decoded 31 sample frames from a 15,061 ms video. The 16,857 ms worker produced two 1536×1656 JPEG contact sheets (478,774 and 454,347 bytes). The media and sheet SHA-256 values matched the receipt. |
| Foreground preview allocation | The production `show_background` tool first opened Settings, then Clock, on two different allocations. Each stale allocation ID was rejected with `SCREEN_LEASE_CHANGED`. Android reported `MirrorActivity` in the foreground for each valid launch. The view switched between the corresponding mirror sockets and rendered [Settings](preview-settings.png) and [Clock](preview-clock.png). |

The viewer test uses a fixture for Codex thread metadata and invokes the real
broker, provider, display host and activity. The video probe uses the production
tool and public network source. These checks cover the staged components on a
fresh SDK image. A complete Taku ROM boot, physical device, and live
model or Figma session were outside this run.

| Candidate artifact | SHA-256 |
| --- | --- |
| Assistant APK | `1dc5e9dde221891b87a8eca4082d18c6b649daf492454fcd7749a6bb745a1a42` |
| Broker JAR | `e15bd2119b5d33b8bcd93489718154208b8da6b105de3798562a247761fd2a69` |
| Notebook APK | `65f30b057a36ea65aa9d8c2cf8fcf72c2033de594c6eafb205dc140b565c4596` |
| Display JAR | `2605d96a58da4e91ebb220c9340cafbb499a442c578fb5663a83fb094e554d80` |
| Pinned Agent APK 0.5.5 (code 17) | `99c03383cf705b753f366bb5ab09e580c93976ca311fb1752394118cbfc4dbdb` |
