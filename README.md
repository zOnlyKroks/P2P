# P2P

Peer-to-peer "Open to LAN" for Minecraft, rebuilt from scratch with **zero external dependencies** and
**no servers of our own**: pure Java on the JDK, no third-party libraries, no helper binaries, no
rendezvous/signaling server, no relay.

Connection establishment is **UDP hole punching**, helped by an automatically discovered public address
(router port forward via PCP / NAT-PMP / UPnP, or a public STUN lookup). Every discovery method can be
switched off in the settings.

## How it works

```
host:  Minecraft LAN server <--TCP-- loopback bridge <--+
                                                        │  reliable UDP stream (selective-repeat ARQ)
                                              punched P2P UDP path
                                                        │
guest: Minecraft client <--TCP-- loopback proxy <-------+
```

### 1. Manual candidate exchange (out-of-band)

Because there is deliberately no signaling server, the two peers exchange their candidate endpoints
through copy-paste codes (via chat, Discord, ...):

1. **Host:** opens a singleplayer world to LAN as usual. The mod binds a dual-stack UDP tunnel socket and
   produces an **offer code**: `P2PA-<room>-<token>-<base64url(candidates)>`.
2. **Guest:** pastes the offer code on the P2P screen. The mod prepares its own UDP socket and produces a
   **reply code**: `P2PB-<room>-<token>-<base64url(replyCandidates)>`, and starts punching probes toward
   every host candidate.
3. **Host:** pastes the guest's reply code and presses *Add friend*. The host validates the room/token and
   starts punching probes toward every guest candidate.
4. Both sides' probes open NAT mappings in both directions. The guest detects the host's first probe and
   automatically tells Minecraft to connect through its loopback proxy; the per-connection `HELLO`/`HELLO_ACK`
   handshake completes over the punched path and data flows directly between the two machines.

Multiple guests can be added by pasting each guest's reply code on the host screen.

### 2. Candidates

Each code carries the sender's candidate endpoints for the tunnel socket:

- **LAN/IPv4** interface addresses (and loopback for same-machine use),
- **IPv6** global addresses (and one ULA address for VPN overlays),
- an automatically discovered **public IPv4 endpoint** (see below), placed first,
- **optional public IPv4** typed into the "public IPv4" field. It is advertised as
  `publicIp:localUdpPort`, which is the correct prediction for routers that preserve source ports
  ("predictable NAT").

#### Public address discovery

Right after the tunnel socket opens (host: on *Open to LAN*; guest: on *Create reply code*), the mod looks for
a public `ip:port` for that socket, stopping at the first success:

1. **Public interface address** – the machine itself has a public IPv4 (no NAT).
2. **PCP** (RFC 6887) on the default gateway, falling back to **NAT-PMP** (RFC 6886). Talks only to the router
   (UDP 5351) and creates a real UDP port forward to the tunnel socket.
3. **UPnP IGD** – SSDP discovery on the LAN, then `AddPortMapping` on the router's WANIPConnection /
   WANPPPConnection service. Also router-only.
4. **Public services** – a STUN binding request (Cloudflare / Google STUN) sent *from the tunnel socket*, which
   yields the socket's real NAT mapping; if UDP is blocked, an HTTPS "what is my IP" lookup (port guessed).

Router answers with a private or CGNAT external address (double NAT) are discarded. Port forwards are renewed
before their lease expires and removed when hosting stops, the reply is cancelled, or the game exits. Gateways
are read from the OS routing table (`/proc/net/route`, `route print`, `route get`).

Settings (`config/p2p.properties`, the **Settings** button on the P2P screen, ModMenu on Fabric, or the
NeoForge mod list):

| key                 | default | effect                                                     |
|---------------------|---------|------------------------------------------------------------|
| `natPcp`            | `true`  | try PCP / NAT-PMP port forwarding                          |
| `natUpnp`           | `true`  | try UPnP port forwarding                                   |
| `natPublicServices` | `true`  | fall back to STUN / HTTPS lookup (these services see your IP) |

With all of them off, behaviour is the original "hole punching only" mode. Symmetric NAT without port
preservation still cannot be traversed without a relay; STUN detects it and the host gets a chat warning.

`./gradlew :core:natProbe [-Pmethods=pcp,upnp,public]` runs discovery once on your machine, prints the
result and removes the port forward again.

### 3. Hole punching

- Both endpoints send token-authenticated `PUNCH` datagrams from their tunnel UDP socket to every peer
  candidate every 200 ms (no replies, no state allocation).
- The guest's per-connection `HELLO` probes travel over the same socket; the host answers `HELLO_ACK` from
  the latched address and forwards the stream to the local LAN port.
- Endpoint roaming is supported: if a valid connection packet arrives from a new address (multi-homed
  interfaces, NAT rebinding), the path is re-latched.

### 4. Reliable transport (pure JDK)

- Segment sequence numbers, cumulative ACK + 32-bit SACK mask.
- RTT/RTO retransmission, fast retransmit, AIMD congestion window, receiver flow-control window.
- Keepalives, reliable FIN and RESET; multiple TCP connections multiplexed over one UDP socket.
- Test hook: `-Dp2p.simulateLoss=0.05` drops 5% of outgoing datagrams.

## Mod glue

- Hooks `IntegratedServer.publishServer` / `unpublishServer` / `stopServer` to start/stop hosting.
- Adds a `P2P` button to the title screen **and to the in-world pause menu** (`PauseScreenMixin`), so the full
  screen is reachable while playing.
- **P2P screen** has two tabs:
  - **Host** tab: if a singleplayer world is loaded it can **Open to LAN** directly from the screen (and
    **Close LAN** again). While hosting it shows the offer code in a selectable text field (Ctrl+C works) plus a
    **Copy** button that writes to the clipboard, the optional public IPv4 field, the reply-code box with
    *Add friend*, and **- / +** max-player controls. Below that is a live, paginated list of **players online**
    (real in-game names with a *Kick* button) and **P2P friends/tunnels** (`connected <address>` or
    `waiting for hole punch` with a *Remove* button that resets their tunnel). Unknown or removed guest IDs are
    rejected by the host before reaching the LAN server, and the list refreshes automatically as people join,
    leave or get kicked.
  - **Join** tab: paste the host's offer code, optionally enter your public IPv4, press *Create reply code*
    (takes a few seconds while the public address is discovered), then *Copy reply code* and wait for the host
    to punch; the game connects automatically.
  - **Settings** button: public address discovery switches and the player cap (same screen as ModMenu's
    *Configure* button on Fabric and the *Config* button in NeoForge's mod list).
- **Adjustable player cap**: vanilla hard-codes `IntegratedServer.getMaxPlayers()` to 8. The mixin returns the
  configured cap instead, applied live (affects login checks and the LAN status ping immediately). Adjust it
  in the Host tab with the `-` / `+` buttons (range 2..100) or edit `config/p2p.properties` (`maxPlayers=8`);
  the value persists across restarts.
- Joining uses a loopback TCP proxy and vanilla `ConnectScreen`; Minecraft's online-mode auth and stream
  encryption still run end-to-end through the tunnel.

## Quick start (development)

Requirements: Java 25 (toolchain pinned) and the bundled Gradle wrapper. No server needs to be started.

1. Start a Fabric client:
   ```powershell
   .\gradlew.bat :fabric:runClient
   ```
2. **Host:** open a singleplayer world, press Escape and click the `P2P` button (or use the title screen
   button). On the **Host** tab press *Open to LAN*, then *Copy* to copy the offer code.
3. **Guest:** open the P2P screen, go to **Join a world**, paste the offer code, press *Create reply code*,
   copy and send the reply code back to the host. Keep the P2P screen open.
4. **Host:** paste the guest's reply code into the Host tab and press *Add friend*. The guest connects
   automatically once the punch lands. Connected players and friends appear live in the Host tab list with
   *Kick* / *Remove* buttons.

## Core self-test

```powershell
.\gradlew.bat :core:selfTest
```

Verifies offer/reply code round-trips (including guest IDs) and rejection of malformed/foreign replies, then
sets up a fake LAN echo server, a tunnel host and a guest, exchanges the codes, marks the reply accepted, and
echoes 512 KiB over the hole-punched path plus four concurrent connections; checks the host-punch detection
callback; adds two more friends and verifies three guests echo concurrently; then checks host-side friend
tracking (`connected` state, connection counts), removal from the list, and that a removed friend can no
longer echo data. Loss simulation:

```powershell
.\gradlew.bat :core:selfTest "-Dp2p.simulateLoss=0.05"
```

`-Dp2p.debug=true` prints per-connection transport state once per second.

## Layout

- `core/` – dependency-free P2P library: `Codec` (codes/candidates), `transport` (ARQ over UDP, endpoint),
  `host`/`guest` (offer/reply punching and TCP bridging), `tools/SelfTest`.
- `common/` – loader-independent Minecraft glue (`P2PManager`, `P2PScreen`, mixins).
- `fabric/`, `neoforge/` – loader entrypoints and metadata (MultiLoader template).

## Limitations / next steps

- Manual out-of-band code exchange is the trade-off for having no signaling server.
- Automatic port prediction beyond `publicIp:localPort` requires binding and probing multiple source ports
  (port prediction ranges) – a natural next step for symmetric-but-predictable NATs.
- Symmetric NAT without port preservation and no reachable IPv6/port-preserving candidate cannot be
  traversed with hole punching alone.
- Windows Firewall may prompt to allow Java's UDP listener; allow it on private networks.
