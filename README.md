# DuelSync (Minecraft 1.8.9 Forge)

Challenge another DuelSync player. The mod queues you both and keeps requeueing until you land in the same duel.
**No server to host:** the mods talk to each other through two free public relays (MQTT) at once, so it keeps working if one is down.

```
/ds challenge Bob [op|boxing] [repeat]  -> Bob gets a clickable [ACCEPT] [DECLINE]
Bob accepts      -> both mods queue at the same moment (relay delay measured)

Each time you land in a game, the mods work out where everyone is:
  - both in the SAME game          -> confirmed by the handshake move (jump + shift taps + swings)
                                      or names; while that's pending, same server + same sidebar
                                      map + countdowns starting together = "hold" (don't dodge)
  - same server, different games   -> different maps, or countdowns out of sync
                                      -> "Matched with Bob!"  (a confirmed game is never dodged)
  - you're in a random's game      -> countdown started but your partner isn't with you
                                      (different server / map / no countdown for them) -> dodge at 2s
  - you're alone in an empty game  -> stay and hold it open; your partner queues to join you
  - both alone in different games  -> the one who landed later leaves to find the other
  - follower dodged                -> waits in /hub (followerWait=hub) until the opener holds an
                                      open game, so only one of you is searching at a time
dodging and the server says "Woah there, slow down!" -> leave through /hub and queue again; if /hub is refused too, disconnect + reconnect (5s)
repeat mode      -> when the game ends, the next round starts automatically. /ds stop to end.
```

The challenger's mod makes the decisions for that duel. The other mod reports what it sees.

## Build

```
cd mod
./gradlew build          (gradlew build on Windows)
```

The jar is `mod/build/libs/duelsync-2.11.1.jar`. Pushing to GitHub also builds it: see the **Actions** tab, under *Artifacts*.

Needs JDK 17 to run Gradle (it downloads Java 8 for the mod itself).

## Use

Both players put the jar in `.minecraft/mods` with Forge 1.8.9. That's it.

| Command | |
|---|---|
| `/ds challenge <player> [mode] [repeat]` | Challenge someone. Modes: `op` (default), `boxing`. Add `repeat` to keep playing rounds |
| `/ds accept [player]` | Accept (latest invite if no name), or click [ACCEPT] |
| `/ds decline [player]` | Decline |
| `/ds cancel` / `/ds stop` | Cancel your duel, or stop repeat mode |
| `/ds status` | Relay connection and duel status |
| `/ds ping <player>` | Check that a player's DuelSync can be reached |
| `/ds who` | Debug: every player name the mod can see in your game |
| `/ds debug` | Print every check in chat with timings (to find delays) |
| `/ds log` | Where the debug log is: `.minecraft/logs/duelsync-debug.log`. Send it (from both PCs) when something goes wrong |

## If challenges don't arrive

1. When you join a server, chat should say **Connected to DuelSync (x/2 relays)**. A red "Can't reach any DuelSync relay" means your network, firewall or antivirus is blocking port 1883.
2. Run `/ds ping <player>`. "No reply" means they're offline, not running the mod, or on a different build.
3. Both players must use a jar built from the same version of this repo (`/ds status` shows the channel and version).

## Settings (`.minecraft/config/duelsync.cfg`)

| Setting | Default | |
|---|---|---|
| `relays` | `broker.emqx.io:1883,broker.hivemq.com:1883` | Public relays. The mod uses all of them at once; players need at least one in common |
| `channel` | private random name | Already unique to this build, so everyone with this jar shares it automatically. Only change it if you want a new private channel (then everyone needs the same value) |
| `modes` | `op=/play duels_op_duel, boxing=/play duels_boxing_duel` | Add more as `name=/play ...` |
| `defaultMode` | `op` | |
| `gameEndPattern` | `(Accuracy\|won the duel!)` | Game over, for repeat mode |
| `repeatDelaySeconds` | `3` | Repeat mode: wait after a game before queueing again |
| `sendingPattern` | matches `Sending you to X!` | Regex, group 1 = server name |
| `countdownPattern` | matches `The game starts in 4 seconds!` | Checked in chat, action bar and titles. Group 1 = seconds |
| `dodgeSecondsBeforeStart` | `1` | Dodge a wrong match this long before the game starts. Sent by a precise timer, so a slow/loading game isn't late |
| `leaveFallbackSeconds` | `10` | Told to leave but no countdown appears: leave after this long |
| `syncToleranceMs2` | `800` | Backup check only: how close both players' countdowns must be |
| `handshakeMove` | `true` | The handshake move. Your character jumps, taps shift and swings for about a second after landing |
| `mapCheck` / `mapPattern` | `true` / `Map: (.+)` | Read the map from the sidebar; different maps = dodge |
| `maxTriesPerRound` | `0` | 0 = keep trying until you're in a match together |
| `strategy` | `hybrid` | `hybrid` = start together, then hold/join open games; `opener` = challenger opens first |
| `followerWait2` | `hub` | Where the follower waits after a dodge: `hub`, `reconnect`, or `none` (requeue right away) |
| `hubCommand` | `/hub` | |
| `rateLimitPattern` | matches "slow down", "too fast", "please wait", "don't spam", "cooldown"... | Server message that, while dodging a wrong match, triggers a reconnect. Player chat (lines with `: `) is ignored |
| `slowDownAction` | `hub` | On "slow down" while dodging: `hub` (leave via the hub, queue again) or `reconnect` |
| `reconnectWaitSeconds` | `5` | Wait after disconnecting before reconnecting |
| `rejoinQueueDelaySeconds` | `3` | Wait after rejoining before queueing again |

## With a duels bot (Duck Dueller)

DuelSync works alongside the Duck Dueller bot (with its `duelsync-compat` change): while a DuelSync duel is active, the bot skips its own queueing, dodging, reconnecting and lobby movement and only fights. Other mods can check `com.duelsync.DuelSync.isBusy()`.

The handshake move is sent straight to the server (not through the keys), and chat/titles are read right after packets are decoded, so another mod can't cancel or hide them.

## Good to know

- The relays are public and free, run by others. They can be slow or go down, and anyone who somehow learned your channel name and the message format could send fake messages. The worst a fake message can do is show a fake invite or make you requeue: the mod only ever runs `queueCommand`.
- The countdown check accounts for relay delay by measuring the round trip between the two mods.
- The main check is finding the opponent inside your own game. The countdown timing is only a backup, because relay delay varies.

## Code

- `mod/src/main/java/com/duelsync/core/`: duel logic and a tiny MQTT client, plain Java with no Minecraft code
- `mod/src/main/java/com/duelsync/`: Minecraft glue (commands, chat/title hooks, config)

### Recognising your partner from packets (2.11)
When you join a game, the server sends the tab list and the players who spawn in. Each player's entry carries their account id and skin, even when the name is hidden. The two mods tell each other their account id and skin, and if your partner shows up in those packets, it's a match straight away: no waiting for chunks or for the handshake move. If the server hides those too, the move still works as before. The debug log has a `Tab list` line for every game showing what the server sent (`=me` / `myskin` mean your own real id/skin came through, so this check can work).
