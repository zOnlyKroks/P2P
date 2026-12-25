# P2P

Play on a friend's singleplayer world over the internet, without setting up port forwarding or a server.
Works on Fabric and NeoForge. Both players need the mod.

## Usage

1. **Host:** open your world, press Escape > *P2P Multiplayer* > *Open to LAN*, and send your friend the offer code.
2. **Friend:** paste it in the *Join* tab, click *Create reply code*, and send that back.
3. **Host:** paste the reply code and click *Add friend*. Your friend joins automatically.

Every friend needs their own reply code. The codes contain your IP addresses, so only send them to people you trust.

## If it doesn't connect

The mod uses UDP hole punching and has no relay, so some strict (symmetric) NATs won't work. Allow Java through your
firewall, and turn on UPnP or PCP on your router if you can.

To find your public address the mod asks your router first, then public STUN/HTTPS services. Each of these can be
turned off in the settings.

## Building

Needs Java 25.

```
./gradlew build
./gradlew :fabric:runClient
./gradlew :core:selfTest
```

## License

[MIT](LICENSE)
