# screen-owner extension

Answers one question before an agent touches a phone: may I act, and on which display?

This comes from running agents on a person's own phones. The rule there is that the agent never takes the screen the person is using. Agent work goes on a separate display, and every input first checks who owns the screen.

## One input, one result

Input (all fields optional):

```json
{"displayId": 0, "package": "com.example.chat", "personApp": "com.example.chat"}
```

- `displayId`: the display the agent is about to use.
- `package`: the app the agent is about to open.
- `personApp`: the app the caller saw on display 0. No registered method reports it, so the caller supplies it.

Result: a JSON verdict plus the raw observations and per-method errors.

```json
{"verdict": "wait", "displayId": 0, "why": "Display 0 is the person's screen (showing com.example.chat). Agent input there would take their focus."}
```

| `verdict` | Meaning |
| --- | --- |
| `act` | Use the active agent display identified by `displayId`. |
| `wait` | The person owns the screen. Do not send input. |
| `unknown` | The data needed is missing. `why` says what failed. No guess is made. |

Rules, in order: display 0 is the person's, so a request for it waits. A missing display is `unknown`. A package already on display 0 waits, because moving it would take the screen. An explicit display must match the listed, active agent display to get `act`; other explicit displays return `unknown`. Without an explicit display, the extension uses the listed, active agent display or returns `wait` if none is available.

## Run it

```sh
node sdk/cli/taku.mjs extension screen-owner --transport adb --serial emulator-5582 --params '{"package":"com.example.chat"}'
```

Without `--params` it reports the verdict for no request.

## Call chain

CLI → `spec/extensions.json` registry → `run(scopedClient, params)` → SDK/facade → ADB → the read-only `displays.status` probe. The extension sends no input, launches no app and changes no display.

## Limits

- `displays.status` lists display IDs and one registered agent display. It does not say which display has focus or whether display 0 is awake. Display 0 is treated as the person's by rule, not observed.
- Without a device, every call fails and the verdict is `unknown`.
- A verdict is a snapshot. Check again right before each input.
- Tested with fake responses only. See `tests/screen-owner.test.mjs`.

## Author and license

Kevin Rajan ([@kvnloo](https://github.com/kvnloo)). Apache-2.0, same as the repository.
