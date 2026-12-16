# P2P

Peer-to-peer "Open to LAN" for Minecraft, rebuilt from scratch with **zero external dependencies**:
pure Java on the JDK, no third-party libraries, no helper binaries, no external services.

A host opens a singleplayer world to LAN as usual, and the mod quietly creates a room on a tiny
rendezvous server (which we also ship and write ourselves). Friends paste the host's invite code
into the P2P screen and get connected through a direct UDP tunnel, with an optional relay fallback
when NAT traversal is impossible.

## How it works

```
guest Minecraft ──TCP──> 127.0.0.1:<proxy>  ──┐
                                               │  P2P core (pure JDK)
                                  reliable UDP stream (selective-repeat ARQ)
                                               │
host  Minecraft <──TCP── 127.0.0.1:<lanPort> <─┘
```

- **Transport** (`core/.../transport`): reliable, ordered byte streams over UDP. Segment sequence
  numbers, cumulative ACK + 32-bit SACK mask, RTT/RTO retransmission, AIMD congestion window,
  receiver flow-control window, keepalives and reliable FIN. One UDP socket multiplexes any number
  of TCP connections by connection ID.
- **Traversal** (`core/.../host`, `guest`, `control`): host registers a room (`CREATE` over TCP,
  `BIND` over UDP), guests join with the room token and learn the host's reflexive + local
  candidates through the rendezvous server. The guest probes all host candidates with `HELLO`
  packets; the first path that answers is latched. If direct punching fails, both sides fall back
  to relaying opaque datagrams through the same rendezvous server.
- **Rendezvous + relay server** (`core/.../server`): a single dependency-free jar. Line-based TCP
  control protocol plus UDP registration/relay on the same port. Default port `47811`.
- **Mod glue** (`common`, `fabric`, `neoforge`): hooks `IntegratedServer.publishServer` /
  `unpublishServer` / `stopServer` to start/stop hosting, adds a `P2P` button to the title screen,
  and a small screen to view the invite code or join a room. Joining opens a loopback proxy and
  uses vanilla `ConnectScreen` to connect to it.

## Quick start (development)

Requirements: Java 25 (the toolchain is pinned to it) and the bundled Gradle wrapper.

1. Start the rendezvous/relay server:
   ```powershell
   .\gradlew.bat :core:rendezvous
   ```
   or run the built jar:
   ```powershell
   java -jar core\build\libs\p2p-core-0.1.0.jar --port 47811
   ```
2. Start a Fabric client:
   ```powershell
   .\gradlew.bat :fabric:runClient
   ```
3. **Host:** open a singleplayer world, open the world options / "Open to LAN". As soon as the
   integrated server publishes, the mod registers a room and prints the invite code to chat and to
   the P2P screen (title screen → `P2P` button bottom-left... top-left). Example:
   `P2P1-ABCDEF-0123...cdef@127.0.0.1:47811`.
4. **Guest:** start the client, click `P2P` on the title screen, paste the invite code and press
   `Join`. The mod establishes the tunnel and Minecraft connects to the world through the local
   loopback proxy.

For remote play, host and guest need to reach the rendezvous server. Set the host's rendezvous
address with `-Dp2p.rendezvous=your.server:47811` (the invite code carries that address, so guests
do not need to configure anything).

## Core self-test

The core can be verified without Minecraft:

```powershell
.\gradlew.bat :core:selfTest
```

This starts an in-process rendezvous server, a fake LAN TCP echo server, a tunnel host and guests,
then echoes 512 KiB over the direct path (plus concurrent connections) and 256 KiB over the forced
relay path. To exercise retransmissions:

```powershell
.\gradlew.bat :core:selfTest "-Dp2p.simulateLoss=0.05"
```

`-Dp2p.debug=true` prints per-connection transport state once per second.

## Layout

- `core/` – dependency-free P2P library and rendezvous/relay server (`p2p-core` jar).
  Bundled into the loader jars, never an external dependency.
- `common/` – loader-independent Minecraft glue (manager, screen, mixins).
- `fabric/`, `neoforge/` – loader entrypoints and metadata (MultiLoader template).

## Current limitations / next steps

- Candidate probing is IPv4-only for now; IPv6 candidates, UPnP/NAT-PMP/PCP port mapping and
  port prediction are natural follow-ups.
- Rooms live in the rendezvous server's memory and expire after 6 hours idle.
- Online-mode authentication and Minecraft's own stream encryption run end-to-end through the
  tunnel as usual.
