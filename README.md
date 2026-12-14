# LocalSend Sync

**LocalSend Sync** is a native Android application (Kotlin + Jetpack Compose) compatible with the open-source **LocalSend Protocol v2** for local Wi-Fi file sharing, extended with a dedicated **Sync** tab for automatic multi-folder backups to peer devices.

---

## Download APK

- **Direct APK (Project Root):** [LocalSendSync.apk](./LocalSendSync.apk)
- **Releases Mirror:** [releases/LocalSendSync.apk](./releases/LocalSendSync.apk)

### Installing on Android
1. Download [`LocalSendSync.apk`](./LocalSendSync.apk) onto your Android device (Android 7.0 / API 24 or higher).
2. Open the downloaded file and allow installation from your browser or file manager if prompted.
3. Connect both devices to the **same Wi-Fi network** and open **LocalSend Sync** (or official LocalSend on desktop/mobile).
4. On Android 13+, grant notification permission when prompted so background transfer and sync progress notifications remain visible while the screen is off.

---

## Key Features

### 1. Receive (LocalSend v2 Server)
- Runs an embedded, zero-OOM streaming HTTP/1.1 server on port **53317** (configurable).
- Broadcasts and listens for **UDP multicast** peer discovery packets on `224.0.0.167:53317` using `WifiManager.MulticastLock`.
- Displays device alias (editable), live LAN IP address, port, and server readiness status.
- Supports **Quick Save** (auto-accept incoming transfers) or interactive incoming approval dialogs showing sender info, file list, sizes, and conflict warnings.
- Configurable save location via Android's Storage Access Framework (`OpenDocumentTree`), defaulting to `Downloads/LocalSend`.

### 2. Send (LocalSend v2 Client)
- Pick **Files** (`OpenMultipleDocuments`), **Media** (zero-permission Android Photo Picker `PickMultipleVisualMedia`), **Folders** (`OpenDocumentTree`), or **Text Snippets**.
- Discovers nearby peers automatically via UDP multicast, plus an on-demand **/24 LAN subnet scan** (for Wi-Fi routers that block multicast) and **Connect by IP** (`ip:port`).
- Supports both **HTTP** and self-signed **HTTPS** LocalSend peers (compatible with official LocalSend desktop/mobile clients).
- Save frequently used devices as **Favorites** in the local Room database.

### 3. Sync (Multi-Folder Matching Backup)
- Dedicated **Sync** tab in the bottom navigation bar (and side navigation rail on tablets/foldables).
- **Multi-Folder Selection:** Add multiple local folders (e.g., `Documents`, `Pictures`, `Downloads`, or custom directories) via `OpenDocumentTree` with persisted URI permissions stored in Room.
- **Matching Folder Mapping:** Files are backed up into the **exact same folder name and nested subfolder hierarchy** on the receiving peer:
  - Example: backing up `Documents/Taxes/2026.pdf` saves directly into `Documents/Taxes/2026.pdf` on the receiving device.
  - On the receiving device, you can optionally choose a custom **Incoming Sync Base Folder** via SAF (`<SyncRoot>/Documents/...`), or leave it on **Auto-Match** to map standard Android folders (`Documents`, `Pictures`, `Downloads`, `DCIM`, `Music`, `Movies`, `Podcasts`, `Audiobooks`) straight into their corresponding public MediaStore folders without requiring broad storage permissions.
- **Conflict Detection & Overwrite Confirmation:**
  - Before uploading, the sender queries the target peer (`POST /api/localsend/v2/sync/check-conflicts`) with all relative file paths.
  - If any files already exist on the receiving device, the sync pauses and presents an **Overwrite Confirmation Dialog** listing every conflicting path alongside local and target file sizes, allowing you to choose **Overwrite All**, **Skip Existing**, or **Cancel**.
  - When syncing to an official LocalSend peer that does not implement the sync conflict endpoint (HTTP 404), LocalSend Sync automatically falls back to standard LocalSend v2 folder-path uploads so subfolders are still preserved.
- **Background Execution & Progress Notification:**
  - Runs transfers inside a dedicated Android Foreground Service (`SyncTransferService`, `foregroundServiceType="dataSync"`).
  - Acquires `PowerManager.PARTIAL_WAKE_LOCK` and `WifiManager.WifiLock` during active transfers so large folder backups continue uninterrupted when the screen turns off.
  - Displays a live progress notification with completion percentage, file counter, transfer speed, current filename, and a **Cancel** action button directly in the notification shade.

### 4. Settings & History
- Configure Device Name (Alias), Server Port, Quick Save mode, default Receive folder, and Incoming Sync base folder.
- Manage saved Favorite peers and review or clear **Transfer History** (stored locally in Room).

---

## Protocol & API Reference

LocalSend Sync implements the **LocalSend Protocol v2** specification alongside an additive conflict-check endpoint:

| Endpoint | Method | Purpose |
| :--- | :--- | :--- |
| `UDP 224.0.0.167:53317` | Multicast | Peer announcement & automatic LAN discovery |
| `/api/localsend/v2/info` | `GET` | Returns device alias, model, version, fingerprint, port, and protocol |
| `/api/localsend/v2/register` | `POST` | Registers peer presence and exchanges device info over HTTP/HTTPS |
| `/api/localsend/v2/prepare-upload` | `POST` | Sends file metadata (`fileName` preserves relative folder paths like `Documents/file.pdf`), awaits approval, returns `sessionId` and per-file upload tokens |
| `/api/localsend/v2/upload` | `POST` | Streams raw binary file payloads in 64 KB chunks (`?sessionId=&fileId=&token=`) |
| `/api/localsend/v2/cancel` | `POST` | Cancels an active transfer session |
| `/api/localsend/v2/sync/check-conflicts` | `POST` | **Sync extension:** inspects target storage for existing relative paths and returns conflicting files with remote sizes and timestamps |

---

## Architecture & Project Structure

- **Language & UI:** Kotlin, Jetpack Compose, Material 3 (Light & Dark themes, adaptive `NavigationBar` / `NavigationRail`, bundled `Space Grotesk`, `Plus Jakarta Sans`, and `JetBrains Mono` fonts).
- **Networking:** OkHttp (streaming `RequestBody` uploads + LAN self-signed TLS support), Moshi (KSP codegen JSON adapters), custom coroutine `ServerSocket` HTTP/1.1 server, and `MulticastSocket` UDP discovery.
- **Local Storage:** Room (`sync_folders`, `favorite_peers`, `transfer_history`), DataStore Preferences (app settings), Android Storage Access Framework (`androidx.documentfile`), and MediaStore (API 29+).
- **Background Processing:** `SyncTransferService` foreground `dataSync` service with notification channel management and wake/Wi-Fi lock lifecycle handling.

```text
app/src/main/java/com/example/
├── LocalSendApplication.kt         # Application entry & TransferCoordinator initialization
├── MainActivity.kt                 # Adaptive 4-tab Navigation shell, SAF/Media launchers & dialogs
├── data/
│   ├── TransferCoordinator.kt      # Central state machine for Send, Sync, Receive, & Conflict flow
│   ├── local/
│   │   ├── AppDatabase.kt          # Room database singleton
│   │   ├── Daos.kt                 # Reactive Flow DAOs for folders, favorites, and history
│   │   ├── Entities.kt             # SyncFolderEntity, FavoritePeerEntity, TransferHistoryEntity
│   │   └── SettingsRepository.kt   # DataStore preferences (alias, port, quickSave, SAF URIs)
│   └── model/
│       ├── ProtocolModels.kt       # LocalSend v2 & Sync conflict Moshi DTOs + PeerDevice
│       └── TransferModels.kt       # Transfer/Sync progress, conflicts, and incoming approval models
├── network/
│   ├── DiscoveryManager.kt         # UDP multicast listener/announcer, /24 subnet scan, IP connect
│   ├── LocalSendClient.kt          # Streaming OkHttp client for HTTP & self-signed HTTPS peers
│   ├── LocalSendServer.kt          # Embedded HTTP/1.1 LocalSend v2 + Sync conflict server
│   ├── NetworkUtils.kt             # Active Wi-Fi IPv4 detection, subnet host builder, formatters
│   └── StorageHelper.kt            # SAF recursive folder scan, path mapping, conflict check & overwrite
├── service/
│   └── SyncTransferService.kt      # Foreground dataSync service, WakeLock, WifiLock & notifications
└── ui/
    ├── LocalSendViewModel.kt       # MVVM StateFlow bridge & SAF permission persistence
    ├── components/
    │   └── CommonComponents.kt     # Peer cards, live transfer banner, Overwrite & Incoming dialogs
    ├── screens/
    │   ├── ReceiveScreen.kt        # Animated radar beacon, device identity, Quick Save & folder
    │   ├── SendScreen.kt           # Files/Media/Folder/Text pickers & nearby peers list
    │   ├── SyncScreen.kt           # Multi-folder backup selector, target peer & sync trigger
    │   └── SettingsScreen.kt       # Network, storage paths, favorites & protocol info
    └── theme/
        ├── Color.kt                # Teal / Obsidian Material 3 palettes
        ├── Theme.kt                # LocalSendSyncTheme
        └── Type.kt                 # Bundled Google Fonts typography
```

---

## Permissions & Privacy

LocalSend Sync operates **100% locally on your Wi-Fi network** with no cloud servers, accounts, analytics, or mock data.

- `INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `CHANGE_WIFI_MULTICAST_STATE` — LAN peer discovery and direct device-to-device file transfer.
- `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`, `WAKE_LOCK` — Keeps active file transfers and folder backups running when the screen turns off.
- `POST_NOTIFICATIONS` — Displays live transfer progress, cancel actions, and incoming transfer alerts (Android 13+).
- **Zero Broad Storage Permissions:** Does **not** request `READ_EXTERNAL_STORAGE`, `WRITE_EXTERNAL_STORAGE`, or `READ_MEDIA_*`. Uses Android Photo Picker, Storage Access Framework (`OpenDocumentTree` / `OpenMultipleDocuments`), and scoped `MediaStore`.

---

## Building & Testing Locally

```bash
# Build debug APK
./gradlew :app:assembleDebug

# Run unit & end-to-end localhost protocol/overwrite Robolectric tests
./gradlew :app:testDebugUnitTest
```
