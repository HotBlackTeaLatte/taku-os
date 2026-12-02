# Real-device cases

These are the cases we have published so far. Each one was recorded on a Pixel 9 running Taku OS. The published cuts are edited for length. Waiting time is shortened and some clips play faster than real time, as marked on screen.

Background music in the edited cuts comes from Pixabay under the Pixabay Content License. App names and logos shown in the videos belong to their owners.

Each section lists the code behind the case and its current state on `main`. Two of the four cases depend on pull requests that are still in review.

| Case | Video | Code on `main` |
| --- | --- | --- |
| [Group dinner](#group-dinner) | [group-dinner.mp4](media/cases/group-dinner.mp4) | Yes |
| [Save a post, get reminded nearby](#save-a-post-get-reminded-nearby) | [notebook-recall.mp4](media/cases/notebook-recall.mp4) | Yes |
| [Menu scan to ordering app](#menu-scan-to-ordering-app) | [menu-scan.mp4](media/cases/menu-scan.mp4) | In review: [#58](https://github.com/Taku-OS/taku-os/pull/58) |
| [Saved post to Figma prototype](#saved-post-to-figma-prototype) | [figma-prototype.mp4](media/cases/figma-prototype.mp4) | In review: [#82](https://github.com/Taku-OS/taku-os/pull/82), [#75](https://github.com/Taku-OS/taku-os/pull/75) |

## Group dinner

*One chat. Dinner sorted.*

The agent reads a WhatsApp group thread about dinner, finds restaurants, sends a poll to the group, books the winner, adds the event to the calendar, and prepares a ride. The app work runs on a background workspace while you keep using the phone.

| Step | What happens | Code |
| --- | --- | --- |
| Plan dinner | WhatsApp context → restaurant search | [`SystemAssistantSession`](agent-module.md), [audio engine](audio-engine-spec.md) |
| Review and vote | Create a poll, choose the group, send | [`MatterStore`](../system/assistant/src/org/agentos/assistant/MatterStore.kt), [`GenUiCard`](../system/agent-app/src/components/GenUiCard.tsx) |
| Book and share | Confirm, then share to WhatsApp | `confirm_action` in [`BackgroundScreenTasks`](../system/assistant/src/org/agentos/assistant/BackgroundScreenTasks.kt) |
| Add to calendar | Save the event and a reminder | Phone tools, Android calendar provider |
| Prepare a ride | Show the fare. The ride is not booked | `confirm_action` |
| Dinner panel | Reservation, calendar, and ride preview in one panel | [`PanelRegistry`](../system/assistant/src/org/agentos/assistant/PanelRegistry.kt) |

Background workspaces are described in [background-workspaces.en.md](background-workspaces.en.md). Booking and sending run only after you confirm. Restaurant photos are missing from the result cards because the recording did not use a paid listings API.

## Save a post, get reminded nearby

*Save it once. Taku brings it back when you're there.*

Screenshot a post in X (or another supported social app) and save it to Taku Notebook. Notebook files it into a list, finds the original post, and resolves the place it mentions. When you later walk near that place, a notification offers **View post** and **Go there**.

Code: [`system/notebook`](../system/notebook/README.md) (`SystemScreenshots`, `NotebookStore`, `NotebookArrivals`) and [TakuArrival](../system/environment-signals/arrival/README.md). The Notebook README has a [short reproduction](../system/notebook/README.md#最短复验) that covers saving, finding the source post, agent recall, and the arrival notification on an emulator with injected locations.

The agent reads the same saved items through `taku_phone.notebook_recall` and `taku_phone.notebook_query`. Systems integrations can use `content://org.agentos.notebook`.

## Menu scan to ordering app

*A menu is just the start.*

Take a photo of a menu with the system camera. Taku labels the dish names and prices on the photo. Hold the voice button and ask for an ordering app, and the agent writes, builds, and opens one. The app shows dish photos, nutrition estimates, and verified posts about the same dish, and keeps a meal history.

| Step | Code |
| --- | --- |
| Scan the menu | Aperture camera patch, `MenuCaptureProvider`, `MenuScan` (ML Kit OCR) — [#58](https://github.com/Taku-OS/taku-os/pull/58) |
| Turn it into an app | [`taku-app-development` skill](../system/assistant/assets/skills/taku-app-development/SKILL.md), menu app kit — [#58](https://github.com/Taku-OS/taku-os/pull/58) |
| Explore, order, track | Generated app (`menu.js`, `MainActivity`) |

The camera and menu-app pieces are in [pull request #58](https://github.com/Taku-OS/taku-os/pull/58) and are not on `main` yet. App generation itself is on `main`. See [`examples/capabilities/apps.generate.sh`](../examples/capabilities/apps.generate.sh).

## Saved post to Figma prototype

*Save a post you love. Turn it into a Figma prototype.*

Save a post with a motion design you like. Ask Taku for a file-upload animation. The agent recalls the saved reference from Notebook, builds the prototype in Figma on a background screen that you can watch, and sends you a link to try it.

| Step | Code |
| --- | --- |
| Save the post | [`SystemScreenshots`, `NotebookStore`](../system/notebook/README.md) |
| Find the saved reference | `NotebookProvider` / `NotebookStore.recall()` |
| Watch Taku build | [`VirtualDisplayHost`](../system/display/src/org/agentos/lab/VirtualDisplayHost.java), [`MirrorActivity`](../system/assistant/src/org/agentos/assistant/MirrorActivity.kt) |
| Figma motion and desktop bridge | [#82](https://github.com/Taku-OS/taku-os/pull/82), [#75](https://github.com/Taku-OS/taku-os/pull/75) |

Notebook, background screens, and mirroring are on `main`. Notebook video reading, the Figma motion skill, and the Figma desktop bridge are still in review.

## What Taku OS can do (web demo recordings)

The README feature sections use five recordings from the interactive web demo (the playground), labelled “Web demo · sample data”. Each one runs a single scene from start to finish, including the steps where the visitor taps the phone:

| Scene | Recording |
| --- | --- |
| I need a change of mood | [playground-mood.mp4](media/cases/playground-mood.mp4) |
| Find a table for 4 that works for everyone | [playground-dinner.mp4](media/cases/playground-dinner.mp4) |
| Screenshot a post about Kyoto | [playground-kyoto.mp4](media/cases/playground-kyoto.mp4) |
| Make me a plant diary to track watering | [playground-plant.mp4](media/cases/playground-plant.mp4) |
| Less Instagram, more about my Kyoto trip | [playground-less.mp4](media/cases/playground-less.mp4) |

The playground is a scripted web demo with sample data, not Taku OS running in the browser. The recordings play at real speed. The white dot marks where the visitor taps. GitHub does not run scripts or embedded pages in a README, so the README shows recordings instead of the live demo.

The README embeds each case as a GitHub-hosted video, so the player loads nothing until you press play. The original 1280×720 MP4s stay in `docs/media/cases/` and are the files linked above. The vertical Notebook recording is centred on a dark 16:9 canvas.
