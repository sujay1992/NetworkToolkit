# Network Toolkit — Android App

A suite of 5 network tools packaged into a single Android application, designed for network debugging, tunneling, and traffic management. The tools are protocol-compatible with their C++ counterparts (Windows/Linux).

## C++ Counterparts

| Tool | Repository |
|------|-----------|
| Port Forwarder | https://github.com/sujay1992/PortForward |
| Proxy Server | https://github.com/sujay1992/ProxyServer |
| Reverse Port Forwarder | https://github.com/sujay1992/ReversePortForward |
| MITM Proxy | https://github.com/sujay1992/MitmProxy |
| File Server | https://github.com/sujay1992/FileServer |

## Overview

| # | Tool | Status | Description |
|---|------|--------|-------------|
| 1 | Port Forwarder | ✅ Done | Multi-rule TCP port forwarding |
| 2 | Proxy Server | ✅ Done | HTTP/HTTPS forward proxy |
| 3 | Reverse Port Forwarder | ✅ Done | Expose local services through a remote server (C++ compatible) |
| 4 | MITM Proxy | ✅ Done | TLS-intercepting proxy with traffic dumping |
| 5 | File Server | ✅ Done | HTTP file server with upload SPA |

## Requirements

- Android 7.0+ (API 24)
- Target SDK: 34 (Android 14)
- JDK 21 for building
- Android SDK with build-tools 34.0.0

## Build

```powershell
$env:JAVA_HOME = "C:\Program Files\Java\jdk-21.0.10"
$env:ANDROID_HOME = "C:\Android\Sdk"
.\gradlew.bat assembleDebug
```

APK output: `app/build/outputs/apk/debug/app-debug.apk`

## Clean

```powershell
.\gradlew.bat clean
Remove-Item -Recurse -Force .gradle
```

## Architecture

- **Package**: `com.example.networktoolkit`
- **Main Activity**: Material card grid (RecyclerView) with 6 entries (5 tools + Logs)
- **Services**: All run as foreground services with `foregroundServiceType="specialUse"` for API 34 compatibility
- **Logging**: Shared `AppLogger` singleton writes timestamped logs to external storage
- **Persistence**: SharedPreferences with JSON arrays for multi-rule tools

### Permissions

| Permission | Purpose |
|------------|---------|
| `INTERNET` | Network access for all tools |
| `ACCESS_NETWORK_STATE` | Detect connectivity |
| `ACCESS_WIFI_STATE` | Show WiFi info |
| `FOREGROUND_SERVICE` | Run tools as foreground services |
| `FOREGROUND_SERVICE_SPECIAL_USE` | API 34 foreground service requirement |
| `POST_NOTIFICATIONS` | Service notifications |

---

## 1. Port Forwarder

Multi-rule TCP port forwarder. Each rule binds a local port and relays all connections to a destination host:port.

### Features
- Multiple forwarding rules (add/delete via UI)
- One ServerSocket per rule, concurrent connections
- Configurable buffer size and max threads
- Live start/stop toggle with status indicator (green/red)
- File-based logging

### Settings
| Field | Default | Description |
|-------|---------|-------------|
| Listen Port | — | Local port to bind |
| Dest Host | — | Destination hostname or IP |
| Dest Port | — | Destination port |
| Max Threads | 200 | Thread pool size |
| Buffer Size | 65536 | Relay buffer (bytes) |
| Logging | On | Enable file logging |

### Rule Persistence
Rules stored as JSON array in SharedPreferences:
```json
[{"listen_port": 8080, "dest_host": "192.168.1.100", "dest_port": 80}]
```

### C++ Version
https://github.com/sujay1992/PortForward

---

## 2. Proxy Server

HTTP/HTTPS forward proxy server. Configure your device or other clients to use this as their HTTP proxy.

### Features
- **HTTPS tunneling**: Handles `CONNECT` method — establishes TCP tunnel for TLS traffic
- **HTTP forwarding**: Rewrites absolute URLs to relative paths, forwards all headers
- Configurable listen address/port, timeouts, buffer size
- Thread pool executor for concurrent clients
- File-based logging

### Settings
| Field | Default | Description |
|-------|---------|-------------|
| Listen Address | 0.0.0.0 | Bind address |
| Listen Port | 8080 | Proxy port |
| Max Threads | 200 | Thread pool size |
| Buffer Size | 65536 | Relay buffer (bytes) |
| Connect Timeout | 10 | Seconds to establish upstream connection |
| Idle Timeout | 60 | Seconds before closing idle connections |
| Logging | On | Enable file logging |

### C++ Version
https://github.com/sujay1992/ProxyServer

---

## 3. Reverse Port Forwarder

Expose local services to the internet through a remote relay server. Operates in **Client** or **Server** mode.

### Protocol

```
Client → Server:  CONTROL\n
Client → Server:  FORWARD <remote_port> <local_host> <local_port>\n  (repeatable)
Client → Server:  READY\n
Server → Client:  OK <remote_port>\n  |  ERROR <remote_port> <reason>\n
Server → Client:  CONNECT <remote_port> <session_id>\n
Client → Server:  (new TCP connection) DATA <session_id>\n
```

### Client Mode

Connects to an RPF server and registers forwarding rules. When external traffic arrives at the server on `remote_port`, the client opens a tunnel to the local service.

**Features:**
- Multiple FORWARD rules per connection
- Auto-reconnect with configurable interval
- Rule lookup map for dispatching CONNECT requests to correct local service

**Settings:**
| Field | Default | Description |
|-------|---------|-------------|
| Server Address | — | RPF server IP/hostname |
| Server Port | 9000 | RPF server control port |
| Reconnect Interval | 5 sec | Delay between reconnection attempts |
| Rules | — | List of (Remote Port → Local Addr:Port) |

### Server Mode

Listens for control connections from RPF clients. Opens public listeners for each requested port and relays traffic.

**Features:**
- First-line discrimination: `CONTROL` → control client, `DATA <id>` → data channel
- Opens one public listener per FORWARD rule
- Session ID tracking (`ConcurrentHashMap`)
- Synchronized control channel writes (thread-safe)
- 10-second timeout cleanup for orphaned sessions

**Settings:**
| Field | Default | Description |
|-------|---------|-------------|
| Listen Address | 0.0.0.0 | Bind address for control port |
| Listen Port | 9000 | Control port |

### Common Settings (Both Modes)
| Field | Default | Description |
|-------|---------|-------------|
| Max Threads | 200 | Thread pool size |
| Buffer Size | 65536 | Relay buffer (bytes) |
| Logging | On | Enable file logging |

### C++ Version
https://github.com/sujay1992/ReversePortForward

---

## 4. MITM Proxy

TLS-intercepting HTTPS proxy with dynamic certificate generation. Decrypts traffic for inspection and dumps to PCAP/binary files.

### Features
- **HTTPS MITM Interception**: Intercepts CONNECT tunnels, performs dual TLS handshakes, relays decrypted traffic
- **Dynamic Certificate Generation**: Per-hostname X.509 certs signed by user CA, copies SANs from real server cert
- **Certificate LRU Cache**: Thread-safe per-host generation with configurable cache size
- **Plain HTTP Proxying**: Rewrites absolute URLs, forwards headers
- **Traffic Dumping**: PCAP (Wireshark-compatible) or binary format, one file per connection
- **Configurable PCAP IPs**: Real client/server IPs or fake (10.0.0.1/10.0.0.2)
- **Fallback Mode**: If CA not loaded, operates as plain CONNECT tunnel (no interception)
- **Dual Notification Icons**: Server icon for MITM mode, warning icon for fallback mode

### Settings
| Field | Default | Description |
|-------|---------|-------------|
| Listen Address | 0.0.0.0 | Bind address |
| Listen Port | 8080 | Proxy port |
| CA Certificate | — | Path to CA cert (PEM) |
| CA Key | — | Path to CA private key (PEM) |
| Max Threads | 100 | Thread pool size |
| Connect Timeout | 10 | Seconds to establish upstream connection |
| Cert Cache Size | 1000 | Max certificates in LRU cache |
| Dump Mode | none | `none`, `bin`, `pcap` |
| Dump Directory | — | Directory for dump files (auto-created) |
| Dump Scope | https | `https` (MITM only) or `all` (HTTP + HTTPS) |
| PCAP IP Mode | real | `real` (actual IPs) or `fake` (10.0.0.x) |
| Logging | On | Enable file + logcat logging |

### Dump Filename Format

```
<YYYYMMDD_HHMMSS>_<hostname>_<conn_id>.<pcap|bin>
```

Example: `20260527_212516_www_youtube_com_5.pcap`

### C++ Version
https://github.com/sujay1992/MitmProxy

---

## 5. File Server

HTTP file server with directory listing, file download, and a built-in single-page upload UI.

### Features
- **Static file serving** with MIME type detection and Content-Length
- **Directory listing** with HTML table interface
- **Embedded single-page upload UI** — multi-file, per-file progress bars
- **Batch upload** — single init call registers all files, returns per-file upload_id and resume offset
- **Resumable uploads** — server detects existing `.part` files and returns resume offset
- **Streaming upload** (`/upload/file`) — entire file in one request body
- **Configurable parallelism** — server advertises `max_parallel_uploads` to the browser UI
- **Multiple storage roots** — serve from multiple directories with named paths
- **Path traversal protection** — `..` components rejected, null bytes blocked
- **File exclusion patterns** — wildcard-based (`*`, `?`) hiding of files
- **Session timeout cleanup** — orphaned uploads auto-expire

### Settings
| Field | Default | Description |
|-------|---------|-------------|
| Listen Address | 0.0.0.0 | Bind address |
| Listen Port | 8080 | HTTP port |
| Storage Roots | InternalStorage | Named directory list (add via Browse) |
| Upload Enabled | On | Allow file uploads |
| Max Upload Size | 104857600 | Maximum upload size in bytes (100 MB) |
| Max Threads | 100 | Thread pool size |
| Max Parallel Uploads | 4 | Concurrent upload streams |
| Upload Chunk Size | 1048576 | Chunk size for resumable uploads (1 MB) |
| Directory Listing | On | Show directory contents |
| Exclude Patterns | — | Comma-separated wildcard patterns to hide |
| Logging | On | Enable file logging |

### API Endpoints
| Method | Path | Description |
|--------|------|-------------|
| GET | `/` | Root directory / upload SPA |
| GET | `/<root>/<path>` | Serve file or directory listing |
| GET | `/upload` | Upload SPA page |
| POST | `/upload/init` | Initialize batch upload (returns upload IDs + resume offsets) |
| POST | `/upload/file` | Stream entire file |
| POST | `/upload/complete` | Complete batch |
| POST | `/upload/complete-file` | Complete single file |
| POST | `/upload/cancel` | Cancel upload |
| GET | `/api/config` | Server config (max_parallel_uploads) |
| GET | `/api/list` | JSON directory listing |

### C++ Version
https://github.com/sujay1992/FileServer

---

## Logging System

All tools share a common logging infrastructure.

- **Logger**: `AppLogger` singleton — writes to both Logcat and external file
- **Log location**: `/sdcard/Android/data/com.example.networktoolkit/files/logs/`
- **Filename format**: `<TAG>_yyyy-MM-dd-HH-mm-ss.txt`
- **Line format**: `yyyy-MM-dd HH:mm:ss <message>`
- **Viewer**: Tap "Logs" on main screen → list of log files (newest first) → tap to view → monospace scrollable text
- **Cleanup**: "Delete All" button with confirmation dialog

## Project Structure

```
app/src/main/
├── java/com/example/networktoolkit/
│   ├── MainActivity.kt              # Main card grid
│   ├── AppLogger.kt                 # Shared file logger
│   ├── PortForwardService.kt        # Port Forwarder service
│   ├── PortForwardActivity.kt       # Port Forwarder UI (multi-rule)
│   ├── ProxyServerService.kt        # Proxy Server service
│   ├── ProxyServerActivity.kt       # Proxy Server UI
│   ├── ReversePortForwardService.kt # RPF service (client + server)
│   ├── ReversePortForwardActivity.kt# RPF UI (mode switch, multi-rule)
│   ├── MitmProxyActivity.kt         # MITM Proxy UI (settings, browse buttons)
│   ├── MitmProxyService.kt          # MITM Proxy foreground service
│   ├── CertGenerator.kt             # Dynamic cert generation + LRU cache (Bouncy Castle)
│   ├── PcapDumper.kt                # Per-connection PCAP writer
│   ├── BinaryDumper.kt              # Per-connection binary dump writer
│   ├── TrafficDumper.kt             # Dump interface
│   ├── FileServerActivity.kt        # File Server UI (storage roots, settings)
│   ├── FileServerService.kt         # File Server HTTP service + UploadManager
│   ├── LogsActivity.kt              # Log file browser
│   └── LogViewActivity.kt           # Single log viewer
├── res/layout/
│   ├── activity_main.xml
│   ├── activity_port_forward.xml
│   ├── activity_proxy_server.xml
│   ├── activity_reverse_port_forward.xml
│   ├── activity_mitm_proxy.xml
│   ├── activity_file_server.xml
│   ├── activity_logs.xml
│   ├── activity_log_view.xml
│   ├── item_tool.xml
│   ├── item_forward_rule.xml
│   └── item_log_file.xml
└── AndroidManifest.xml
```

## Dependencies

- `androidx.core:core-ktx:1.12.0`
- `androidx.appcompat:appcompat:1.6.1`
- `com.google.android.material:material:1.11.0`
- `androidx.constraintlayout:constraintlayout:2.1.4`
- `org.bouncycastle:bcprov-jdk15on:1.70` — Cryptographic provider (replaces Android's stripped BC)
- `org.bouncycastle:bcpkix-jdk15on:1.70` — X.509 certificate generation, PEM parsing
