# BlueBLE

Offline two-way peer-to-peer voice & data communication over Bluetooth Low Energy (BLE).

## Android ↔ Future iOS Wire Compatibility Spec

Both Android and a future iOS **CoreBluetooth** companion share the exact same GATT layout and binary framing:

### GATT Service & Characteristic
- **Primary Service UUID:** `0000feed-6969-6767-0420-00805f9b34fb`
- **Duplex Characteristic UUID:** `0000face-6969-6767-0420-00805f9b34fb`
  - Properties: `WRITE | WRITE_WITHOUT_RESPONSE | NOTIFY | READ`
  - Permissions: `READ | WRITE`
- **Descriptor:** Standard CCCD `00002902-0000-1000-8000-00805f9b34fb`
- **Direction:**
  - **Central → Peripheral:** GATT Write (`WRITE_WITHOUT_RESPONSE` for voice, `WRITE` for control/data)
  - **Peripheral → Central:** GATT Notify (after Central subscribes to CCCD)

### Advertising Format
- **Primary Advertisement:** Flags + 128-bit `SERVICE_UUID` only (guaranteed < 31 bytes)
- **Scan Response:** Optional Service Data keyed by `SERVICE_UUID` containing UTF-8 local Peer ID (e.g. `UT-4A9F`)

### Packet Framing (`UTPacket`, Big-Endian)
| Offset | Size | Field | Notes |
|---|---|---|---|
| 0 | 2 | `sync` | `0x2DD4` |
| 2 | 1 | `type` | `0x01` CONTROL, `0x02` VOICE, `0x03` IMAGE, `0x04` VIDEO, `0x05` DATA |
| 3 | 2 | `seq` | Unsigned 16-bit sequence number |
| 5 | 2 | `len` | Unsigned 16-bit payload length |
| 7 | 1 | `checksum` | XOR of all payload bytes |
| 8 | `len` | `payload` | UTF-8 command/text or raw G.711 μ-law bytes |

### Voice Codec & MTU
- **Codec:** G.711 μ-law (ITU-T), 8 kHz mono, 20 ms frames (`160` samples = `160` bytes payload)
- **Packet Size:** `8 + 160 = 168` bytes → requires **ATT MTU ≥ 171 bytes** (app requests `247`)
- **PHY:** Requests `LE 2M PHY` when supported for higher throughput and lower airtime

### Control Commands (`PacketType.CONTROL`, UTF-8)
- `HELLO|<peerId>|<name>`
- `CALL_START`
- `CALL_ACCEPT`
- `CALL_END`
- `PING` / `PONG`
