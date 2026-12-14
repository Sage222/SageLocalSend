# SageLocalSend

**SageLocalSend** is a native Android application (Kotlin + Jetpack Compose) compatible with the open-source **LocalSend Protocol v2** for local Wi-Fi file sharing, extended with:
- A dedicated **Sync** tab for automatic multi-folder backups preserving **exact, identical full source-to-target folder paths** (e.g., `Mp3s/#90s/` on the source saves directly into `Mp3s/#90s/` on the target).
- Built-in **Root (`su`) + Shizuku** integration to browse, send, and sync files inside restricted `Android/data` and `Android/obb` folders (uses Root automatically when available on rooted devices, and falls back to Shizuku on non-rooted devices).

---

## Download APK

- **Direct APK (Project Root):** [SageLocalSend.apk](./SageLocalSend.apk)
- **Releases Mirror:** [releases/SageLocalSend.apk](./releases/SageLocalSend.apk)

### Installing on Android
1. Download [`SageLocalSend.apk`](./SageLocalSend.apk) onto your Android device (Android 7.0 / API 24 or higher).
2. Open the downloaded file and allow installation from your browser or file manager if prompted.
3. Connect both devices to the **same Wi-Fi network** and open **SageLocalSend** (or official LocalSend on desktop/mobile).
4. **For Exact Root Folder Paths (e.g., `Mp3s/#90s`):** On the receiving device (Android 11+), grant **All Files Access** (tap **Allow** in Sync or Settings), **Root**, or **Shizuku** so SageLocalSend can create and overwrite arbitrary top-level folders under `/storage/emulated/0/` identically to the source device.
5. **For `Android/data` Access:**
   - **Rooted devices (Magisk / KernelSU):** SageLocalSend automatically checks for `su` (`uid=0`) on startup, or tap **Check Root** in Settings or the `Android/data` picker to grant root access.
   - **Non-rooted devices:** Start the **Shizuku** app (via Wireless Debugging or ADB), then tap **Browse Android/data** in Send or **Android/data** in Sync to authorize SageLocalSend.

---

## Key Features

### 1. Receive (LocalSend v2 Server)
- Runs an embedded, zero-OOM streaming HTTP/1.1 server on port **53317** (configurable).
- Broadcasts and listens for **UDP multicast** peer discovery packets on `224.0.0.167:53317` using `WifiManager.MulticastLock`.
- Displays device alias (editable), live LAN IP address, port, and server readiness status.
- Supports **Quick Save** (auto-accept incoming transfers) or interactive incoming approval dialogs showing sender info, file list, sizes, and conflict warnings.
- Configurable save location via Android's Storage Access Framework (`OpenDocumentTree`), defaulting to `Downloads/SageLocalSend`.

### 2. Send (LocalSend v2 Client)
- Pick **Files** (`OpenMultipleDocuments`), **Media** (Android Photo Picker `PickMultipleVisualMedia`), **Folders** (`OpenDocumentTree`), **Text Snippets**, or **Browse Android/data (Root / Shizuku)** for restricted app data directories.
- Discovers nearby peers automatically via UDP multicast, plus an on-demand **/24 LAN subnet scan** and **Connect by IP** (`ip:port`).
- Supports both **HTTP** and self-signed **HTTPS** LocalSend peers (compatible with official LocalSend desktop/mobile clients).
- Save frequently used devices as **Favorites** in the local Room database.

### 3. Sync (Exact Full-Path Multi-Folder Backup)
- Dedicated **Sync** tab in the bottom navigation bar (and side navigation rail on tablets/foldables).
- **Exact Source-to-Target Path Preservation:**
  - Extracts the full nested storage path from SAF tree URIs (e.g., `primary:Mp3s/#90s` → `Mp3s/#90s`) and privileged Root / Shizuku paths (`Android/data/<package>/...`) without dropping parent directories or redirecting custom folders into `Documents/`.
  - On the receiving device, writes directly to `/storage/emulated/0/<exact full path>` using All Files Access, Root, Shizuku, or a chosen SAF target root.
- **Multi-Folder Selection:** Add multiple regular folders (`Add Folder`) and/or `Android/data` folders (`Android/data` via Root or Shizuku); selections and stats persist in Room.
- **Conflict Detection & Overwrite Confirmation:**
  - Queries the target peer (`POST /api/localsend/v2/sync/check-conflicts`) before uploading.
  - If any target files already exist at the matching path, prompts with an **Overwrite Confirmation Dialog** listing conflicting paths and local vs. target file sizes (**Overwrite All**, **Skip Existing**, or **Cancel**).
- **Background Execution & Progress Notification:**
  - Runs transfers inside a dedicated Android Foreground Service (`SyncTransferService`, `foregroundServiceType="dataSync"`) with `PARTIAL_WAKE_LOCK` and `WifiLock` so transfers continue reliably when the screen turns off, complete with a live progress notification and Cancel action.

### 4. Root (`su`) & Shizuku Integration (`Android/data` & `Android/obb`)
- **Root-first (`RootFileManager`):** Automatically checks common `su` binary paths and `su -c id` (`uid=0`) without hanging on non-rooted devices. Uses safely single-quoted POSIX commands with direct process streaming (`InputStream` / `OutputStream`) for zero-OOM file transfers of any size.
- **Shizuku fallback (`ShizukuManager`):** Uses `dev.rikka.shizuku:api` & `dev.rikka.shizuku:provider` (`13.1.5`) with a custom AIDL `ShizukuFileService` UserService streaming files via native OS `ParcelFileDescriptor` handles on non-rooted devices.
- Built-in **Android/data File & Folder Browser** with quick jumps to `Android/data`, `Android/obb`, and `Internal Storage`, plus a live active backend indicator (`ROOT (su)` or `SHIZUKU`).
- Works on both sending devices (reading from `Android/data`) and receiving devices (writing back to `Android/data` or exact root paths).

---

## Protocol & API Reference

SageLocalSend implements the **LocalSend Protocol v2** specification plus a sync conflict-check endpoint:

| Endpoint | Method | Purpose |
| :--- | :--- | :--- |
| `UDP 224.0.0.167:53317` | Multicast | Peer announcement & automatic LAN discovery |
| `/api/localsend/v2/info` | `GET` | Returns device alias, model, version, fingerprint, port, and protocol |
| `/api/localsend/v2/register` | `POST` | Registers peer presence and exchanges device info over HTTP/HTTPS |
| `/api/localsend/v2/prepare-upload` | `POST` | Sends file metadata with exact relative paths (e.g., `Mp3s/#90s/song.mp3`), awaits approval, returns `sessionId` and file tokens |
| `/api/localsend/v2/upload` | `POST` | Streams raw binary file payloads in 64 KB chunks (`?sessionId=&fileId=&token=`) |
| `/api/localsend/v2/cancel` | `POST` | Cancels an active transfer session |
| `/api/localsend/v2/sync/check-conflicts` | `POST` | Checks target storage for existing files at exact relative paths and returns remote sizes & timestamps |

---

## Architecture & Project Structure

```text
app/src/main/
├── aidl/com/example/shizuku/
│   └── IShizukuFileService.aidl    # AIDL contract for privileged Shizuku file I/O & ParcelFileDescriptor
└── java/com/example/
    ├── LocalSendApplication.kt     # Application entry & TransferCoordinator initialization
    ├── MainActivity.kt             # Adaptive 4-tab shell, SAF/Shizuku pickers, All Files Access launcher
    ├── data/
    │   ├── TransferCoordinator.kt  # Central state machine for Send, Sync, Receive, & Conflict flow
    │   ├── local/                  # Room database (sync_folders, favorite_peers, transfer_history) & DataStore
    │   └── model/                  # LocalSend v2 Moshi DTOs & transfer domain models
    ├── network/
    │   ├── DiscoveryManager.kt     # UDP multicast listener/announcer, /24 subnet scan, IP connect
    │   ├── LocalSendClient.kt      # Streaming OkHttp client (HTTP, self-signed HTTPS, SAF & Shizuku URIs)
    │   ├── LocalSendServer.kt      # Embedded HTTP/1.1 LocalSend v2 + Sync conflict server
    │   ├── NetworkUtils.kt         # Active Wi-Fi IPv4 detection, subnet host builder, formatters
    │   └── StorageHelper.kt        # Exact full-path extraction, All Files Access, Shizuku & SAF I/O
    ├── service/
    │   └── SyncTransferService.kt  # Foreground dataSync service, WakeLock, WifiLock & progress notification
    ├── shizuku/
    │   ├── RootFileManager.kt      # Root (su) detection, recursive scanning, and streaming file I/O
    │   ├── ShizukuFileService.kt   # Privileged UserService running in Shizuku shell/root process
    │   └── ShizukuManager.kt       # Binder lifecycle, permission requests, and ParcelFileDescriptor streams
    └── ui/
        ├── LocalSendViewModel.kt   # MVVM StateFlow bridge & permission persistence
        ├── components/             # Peer cards, live transfer banner, Shizuku Browser & Overwrite dialogs
        ├── screens/                # ReceiveScreen, SendScreen, SyncScreen, SettingsScreen
        └── theme/                  # Teal / Obsidian Material 3 theme & bundled Google Fonts
```

---

## Building & Testing Locally

```bash
# Build debug APK
./gradlew :app:assembleDebug

# Run unit & end-to-end localhost protocol/path/overwrite Robolectric tests
./gradlew :app:testDebugUnitTest
```
