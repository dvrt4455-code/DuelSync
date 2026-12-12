# DuelSync (Minecraft 1.8.9 Forge)

Challenge another DuelSync player. The mod queues you both and keeps requeueing until you land in the same duel.

```
/ds challenge Bob          -> Bob gets [ACCEPT] [DECLINE] in chat
Bob accepts                -> both mods run /play duels_op_duel
"Sending you to mini183AK!" -> each mod reports the server name to the backend
  different servers         -> both leave (at the 2s countdown mark) and requeue
  same server               -> each mod reports the countdown (5, 4, 3...)
     countdowns in sync     -> "Matched with Bob!"
     out of sync            -> same mini server but a different duel: leave at 2s and requeue
  still unconfirmed at 2s   -> leave and requeue anyway
```

## Folders

- `mod/` — the Forge mod (Java)
- `backend/` — the small server every mod connects to (Node.js, no packages needed)

## 1. Run the backend

You need Node.js 18 or newer on a machine everyone can reach (a VPS, or the same box as your Minecraft server).

```
cd backend
node server.js
```

It listens on TCP port **25600**. Open that port in your firewall. Settings are environment variables:

| Variable | Default | What it does |
|---|---|---|
| `PORT` | 25600 | Port to listen on |
| `MAX_ATTEMPTS` | 15 | Give up after this many requeues |
| `REQUEUE_DELAY_MS` | 2500 | Wait before requeueing when not in a match yet |
| `REPORT_WINDOW_MS` | 10000 | After one player lands, how long to wait for the other |
| `SYNC_TOLERANCE_MS` | 400 | Max gap between both players seeing the same countdown number |
| `VERIFY_TIMEOUT_MS` | 20000 | Same server, but no countdown seen. If **neither** player sees one, the match is accepted on server name alone |
| `ALLOW_OFFLINE` | off | Skip the Mojang account check. **Testing only** |

Accounts are verified with Mojang the same way an online-mode server does it, so nobody can pretend to be someone else. The player's login token never leaves their PC.

Self-test: `node test.js` (simulates two players).

## 2. Build the mod

**Easiest (no setup):** push this folder to a GitHub repo. The included GitHub Action builds the jar. Download it from the run's *Artifacts* (`duelsync-jar`).

**On your PC:** install JDK 17 and JDK 8 ([Adoptium](https://adoptium.net/temurin/releases)), then:

```
cd mod
gradlew build        (Windows)
./gradlew build      (Mac/Linux)
```

The jar is `mod/build/libs/duelsync-1.0.0.jar`. Ignore any jars in other folders.

To test in a dev client: open `mod/` in IntelliJ (Gradle JVM = 17, project SDK = 8) and run *Minecraft Client*. DevAuth is included, so you can log in with a real account.

## 3. Configure the mod

After the first launch, edit `.minecraft/config/duelsync.cfg`:

- `host` / `port` — your backend's address (default `127.0.0.1:25600`)
- `queueCommand` — default `/play duels_op_duel`
- `sendingPattern` — regex for "Sending you to X!"
- `countdownPattern` — regex for the countdown, checked in chat, the action bar and on-screen titles. The default handles `The game starts in 5 seconds!`, `Starting in 3s`, and a title that is just `5`
- `leaveAtSeconds` — leave the wrong match at this countdown number (default `2`, `-1` = leave right away)
- `leaveFallbackSeconds` — if told to leave but no countdown appears (still waiting for an opponent), leave after this long (default `10`)

## Commands

| Command | |
|---|---|
| `/ds challenge <player>` | Challenge someone (tab-completes names) |
| `/ds accept [player]` | Accept (latest invite if no name). Or click [ACCEPT] |
| `/ds decline [player]` | Decline |
| `/ds cancel` | Cancel your duel |
| `/ds status` | Connection and duel status |

## Limits worth knowing

- The countdown check compares *when* both players see the same number. Two separate duels on the same mini server that happen to start within ~0.4s of each other would look the same. Lower `SYNC_TOLERANCE_MS` if that happens, but keep it above normal ping differences.
- If your countdown is only on the scoreboard sidebar, it isn't detected. Tell me and I'll add it.
- The mod only runs `queueCommand`. The backend can't make it run anything else.
