# Fixed-template Menu App

The development ROM installs the manifest, Java sources, web template and build
scripts under `/system_ext/etc/taku/app-kit`. Run the menu builder from an
Android shell with permission to read the input and install for the active user.

The template ships on a clean development ROM. Building an APK also requires a
separately provisioned [native toolchain](../README.md#java-native-apk-path).
By default the builder looks under `/data/local/agentos/light-app-lab`.
Its `toolchain/` directory supplies
`ecj.jar`, `d8.dex`, `android.jar`, `android.classes.jar`, `apksigner.dex`,
`debug.pk8` and `debug.x509.pem`. Its `native/` directory supplies executable
`aapt`, `aapt2` and `zipalign` with their shared libraries in `native/lib/`.
To use another installation, export `APP_KIT_TOOLCHAIN_DIR` and/or
`APP_KIT_NATIVE_DIR` as absolute paths in the calling shell. Each override
replaces its corresponding default, including during packaging and signing.
Builds write temporary projects under `light-app-lab/generated/`.

```sh
builder=/system_ext/etc/taku/app-kit/menu-app/build.sh
sh "$builder" --check-env && sh "$builder" /path/to/menu.json
```

The read-only preflight checks the ROM files, readable compiler and signing
files, executable native tools and their library directory. It returns 0 with
`APP_KIT_STATUS=files_present` when these paths are present. Running the tools
requires compatible Android binaries and libraries on an API 36+ device.
Both invocations return 69 for missing files, list every missing or inaccessible
path on stderr and stop before creating a project. Exit 2 indicates invalid
arguments or a relative override. If the tools are missing, report the paths
and present the dishes, prices and ordering suggestions directly in Chat.

On a successful build, stdout contains one line of the form
`taku-menu-app:org.agentos.generated.menu.m` followed by 32 lowercase hexadecimal
digits. The script checks that the package is installed and exposes the Chat
launch action before emitting this receipt. The app stays closed. Validation
and build failures exit nonzero and send diagnostics to stderr.

## Input

The top-level JSON object contains `venue`, `currency` and `dishes`.

- Venue provides string fields `name`, `address` and `placeId`. Use an empty
  string for an unknown field. The launcher label uses the venue name when available.
- Currency uses a three-letter ISO 4217 code. Each dish has a unique string
  `id`, a nonempty `name`, a nonnegative integer `priceMinor` in that currency's
  minor units, and an `ingredients` array of strings. Each of `kcal`, `carbs`,
  `fat` and `protein` can be a nonnegative number or null.
- A dish may include an `image` and any recommendations. For images, pass
  `images/<filename>.jpg`, `.jpeg`, `.png`, or `.webp` relative to the JSON
  file. Filenames accept letters, numbers, underscores and hyphens. The builder
  decodes and re-encodes supplied images before packaging. When `image` is
  omitted or empty, the builder uses the phone's local image gateway to generate
  a transparent illustration from the dish name and ingredients. It generates
  up to four illustrations concurrently and waits up to 120 seconds for the
  batch. Failed or timed-out illustrations leave the dish using its placeholder
  and log a diagnostic to stderr. The Chat cover uses the first supplied dish
  image, or the first successfully illustrated dish in menu order.
- Each recommendation provides `url`, `platform`, `author`, `title`,
  `restaurantPlaceId`, `dishId` and `verified: true`, with optional `thumbnail`,
  `type` and `excerpt`. Verify the post, venue and dish before adding a
  recommendation. The builder checks the identifiers and the HTTPS path to the
  original post. The generated app shows only posts that its corresponding
  Android social app can handle.

Every build packages the same local HTML, CSS and JavaScript with the validated
menu data and selected images. Each package gets its own local order and meal
history.
