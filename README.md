# DuelSync (Minecraft 1.8.9 Forge)

Challenge another DuelSync player. The mod queues you both and keeps requeueing until you land in the same duel.
**No server to host:** the mods talk to each other through a free public relay (MQTT).

```
/ds challenge Bob            -> Bob gets [ACCEPT] [DECLINE] in chat
Bob accepts                  -> both mods run /play duels_op_duel
"Sending you to mini183AK!"  -> both mods compare server names
  different servers          -> both leave at the 2s countdown mark and requeue
  same server                -> both compare "The game starts in 4 seconds!" timing
     in sync                 -> "Matched with Bob!"
     out of sync             -> same mini server, different duel: leave at 2s and requeue
  still unconfirmed at 2s    -> leave and requeue anyway
dodging and server says "slow down" -> disconnect, reconnect, queue again and carry on
```

The challenger's mod makes the decisions for that duel. The other mod reports what it sees.

## Build

```
cd mod
./gradlew build          (gradlew build on Windows)
```

The jar is `mod/build/libs/duelsync-2.0.0.jar`. Pushing to GitHub also builds it: see the **Actions** tab, under *Artifacts*.

Needs JDK 17 to run Gradle (it downloads Java 8 for the mod itself).

## Use

Both players put the jar in `.minecraft/mods` with Forge 1.8.9. That's it.

| Command | |
|---|---|
| `/ds challenge <player>` | Challenge someone (tab-completes names) |
| `/ds accept [player]` | Accept (latest invite if no name), or click [ACCEPT] |
| `/ds decline [player]` | Decline |
| `/ds cancel` | Cancel your duel |
| `/ds status` | Relay connection and duel status |

## Settings (`.minecraft/config/duelsync.cfg`)

| Setting | Default | |
|---|---|---|
| `relayHost` / `relayPort` | `broker.hivemq.com` / `1883` | Public relay. If it's ever down, `broker.emqx.io` also works. Everyone must use the same one |
| `channel` | private random name | Already unique to this build, so everyone with this jar shares it automatically. Only change it if you want a new private channel (then everyone needs the same value) |
| `queueCommand` | `/play duels_op_duel` | |
| `sendingPattern` | matches `Sending you to X!` | Regex, group 1 = server name |
| `countdownPattern` | matches `The game starts in 4 seconds!` | Checked in chat, action bar and titles. Group 1 = seconds |
| `leaveAtSeconds` | `2` | Leave the wrong match at this countdown number (`-1` = right away) |
| `leaveFallbackSeconds` | `10` | Told to leave but no countdown appears: leave after this long |
| `syncToleranceMs` | `500` | How close both players' countdowns must be to count as the same match |
| `maxAttempts` | `15` | Give up after this many requeues |
| `rateLimitPattern` | matches "slow down", "too fast", "please wait", "don't spam", "cooldown"... | Server message that, while dodging a wrong match, triggers a reconnect. Player chat (lines with `: `) is ignored |
| `reconnectDelaySeconds` | `3` | Wait after disconnecting before reconnecting |
| `rejoinQueueDelaySeconds` | `3` | Wait after rejoining before queueing again |

## Good to know

- The relay is public and free, run by someone else. It can be slow or go down, and anyone who somehow learned your channel name and the message format could send fake messages. The worst a fake message can do is show a fake invite or make you requeue: the mod only ever runs `queueCommand`.
- The countdown check accounts for relay delay by measuring the round trip between the two mods.
- Two separate duels on the same mini server that start within `syncToleranceMs` of each other would look like one match.

## Code

- `mod/src/main/java/com/duelsync/core/`: duel logic and a tiny MQTT client, plain Java with no Minecraft code
- `mod/src/main/java/com/duelsync/`: Minecraft glue (commands, chat/title hooks, config)
