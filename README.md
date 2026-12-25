# Global PHP Shell

A local PHP shell for Android that runs standalone PHP applications and web interfaces inside an isolated internal sandbox without external servers or storage permissions.

> ⚠️ **Security Notice**
> The application operates strictly inside its private internal sandbox (`filesDir/workspace`) and **does not request external storage permissions** (`MANAGE_EXTERNAL_STORAGE` / `WRITE_EXTERNAL_STORAGE`). However, PHP scripts have full read/write access to all files within the workspace. **Avoid running untrusted PHP scripts** alongside sensitive project data in the same workspace.

## Key Features

- **Zero Storage Permissions**: runs entirely inside an isolated internal sandbox (`workspace`) with no access to personal photos, downloads, or shared device storage.
- **Multi-Worker Built-in PHP Server**: runs an embedded local PHP server in the background (`ShellService`) with configurable parallel worker processes (`PHP_CLI_SERVER_WORKERS`) for concurrent HTTP request handling.
- **Integrated WebView**: opens the local web application in full-screen mode with support for modern JavaScript, GET parameters, and Web APIs.
- **ZIP Import & Export Shortcuts**: long-press the app icon to import a project archive into the sandbox (`Import from ZIP`) or back up the current workspace to a `.zip` file (`Export to ZIP`).
- **System Text Selection (`GPS`)**: optionally adds a `GPS` action to the Android system text-selection menu to forward selected text directly to your web app via a JavaScript event.
- **"Open with" File Support (`GPS: *.html viewer` and `GPS`)**: renders standalone `.html` / `.htm` files in a separate isolated window (`HtmlViewerActivity`) without PHP execution or linked local file access, and imports any file opened via the `GPS` option into `workspace/inbox/` while forwarding its metadata (`path`, `name`, `size`) to your web app.
- **Application Configuration (`app.ini`)**: configure the project directory, entry script, port, worker count, window title, network access, logging, and text-selection menu integration.
- **Flexible PHP Configuration (`php.ini`)**: automatically creates and applies PHP settings (file upload limits, extensions, error handling, CA certificates).

## Workspace Structure

On first launch, you can either import an existing project from a `.zip` archive or deploy the default starter structure inside the internal sandbox:

```text
<App_Internal_Files>/workspace/
├── app.ini             # Shell and server startup settings
├── php.ini             # PHP interpreter configuration
├── ip.info             # Current IP addresses (local and LAN), updated once at startup
├── inbox/              # Incoming files received via Android "Open with" -> GPS
└── myapp/
    └── app.php         # Starter application script
```

- **`ip.info`** — a utility file containing the device's current IP addresses (local `127.0.0.1` and LAN address), updated automatically once at server startup.
- **`inbox/`** — directory where incoming files opened via Android's **Open with → GPS** menu are copied (overwriting files with the same name) so PHP scripts can read them directly.

## Managing Projects via App Shortcuts

Long-press the **GPS** icon on your launcher home screen to access workspace management actions:

- **Import from ZIP**: opens the system file picker for a `.zip` archive, stops the PHP server, clears the current `workspace`, safely unpacks the archive (automatically stripping a single top-level wrapper folder if present), and restarts the server.
- **Export to ZIP**: opens the system save dialog and packs the current `workspace` into a `.zip` archive (excluding temporary runtime files such as `php_server.log`, `ip.info`, and `last_error.txt`).

## Configuring `app.ini`

The `app.ini` file inside the workspace controls the shell startup parameters:

```ini
[app]
dir = myapp
entry = app.php
lan = false
port = 8080
workers = 1
title = MyApp
allow_external_links = true
log = false
gps_menu = false
```

- **`dir`** — project folder relative to `workspace` (default: `myapp`).
- **`entry`** — main entry script of the application (default: `app.php`).
- **`lan`** — local network access (`false` — `127.0.0.1` only, `true` — binds to `0.0.0.0` for access from other devices over Wi-Fi or hotspot).
- **`port`** — local web server port (default: `8080`).
- **`workers`** — number of parallel PHP server worker processes (`1`–`16`, default: `1`). Set to `1` to run in single-process mode.
- **`title`** — application window/notification title.
- **`allow_external_links`** — allow navigating to external links (`true` / `false`).
- **`log`** — enable or disable server logging (`true` / `false`).
- **`gps_menu`** — enable or disable the `GPS` item in the Android system text-selection context menu (`true` / `false`, default: `false`).

## System Integration Events

Once the workspace is initialized:

1. **Selected Text (`gpsProcessText`)**: when `gps_menu = true` is set in `app.ini`, selecting text in any Android app shows the **GPS** option. Tapping it opens or brings the shell window to the foreground and dispatches `gpsProcessText` on `window` with the string in `event.text`:

```javascript
window.addEventListener('gpsProcessText', (event) => {
  console.log('Selected text:', event.text);
});
```

2. **Opening `.html` Files (`GPS: *.html viewer`)**: `.html` / `.htm` files opened via Android's "Open with" menu launch in a separate isolated viewer window (`HtmlViewerActivity`) that streams the file directly from disk without loading it into RAM, with PHP execution and linked local resource requests blocked.

3. **Opening Any File via `GPS` (`gpsOpenFile`)**: selecting **GPS** in Android's "Open with" menu for any file copies it into `workspace/inbox/<filename>`, brings the shell window to the foreground, and dispatches `gpsOpenFile` on `window` with the internal sandbox path in `event.path`, file name in `event.name`, and file size in bytes in `event.size`:

```javascript
window.addEventListener('gpsOpenFile', (event) => {
  console.log('File name:', event.name);
  console.log('Sandbox path:', event.path);
  console.log('File size (bytes):', event.size);
});
```

## Quick Start

1. **Installation**: download `global-php-shell.apk` from the Releases section and install it on your Android device.
2. **Workspace Setup**: on first launch, choose **Default project** (creates `app.ini`, `php.ini`, and `myapp/app.php`) or **Import from ZIP** to load an existing application.
3. **Launch**: the app starts the local PHP server and opens your web interface.
4. **Updating & Backup**: use the launcher icon long-press shortcuts (**Import from ZIP** / **Export to ZIP**) to update code or export your project and SQLite databases.

## Building from Source

The project can be built using standard Android Gradle tools or automatically via GitHub Actions (`.github/workflows/build-apk.yml`):

```bash
./gradlew assembleDebug
```

The compiled APK will be located in `app/build/outputs/apk/debug/`.

## License

This project is freely distributed for personal use and local development.
