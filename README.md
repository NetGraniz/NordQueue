# NordQueue

Queue players on Velocity, give priority access and send players to a waiting server when the main server goes offline.

## Install

1. Download [the latest NordQueue release](https://github.com/NetGraniz/NordQueue/releases/latest).
2. Stop your Velocity proxy. Put the JAR in its `plugins` folder. Remove any older NordQueue JAR.
3. Start it to create the settings files.

Works with Minecraft 26.3 game servers. Built for Velocity 4.2.1 (snapshot) with Java 25.

## First setup

1. Register two servers in Velocity's `velocity.toml` under `[servers]`. One hosts waiting players and the other runs the game.
2. Open `plugins/nordqueue/config.properties`. Set `queue-server` and `main-server` to the registered names, not IP addresses. The defaults are `queue` and `main`.
3. Set `main-capacity` to the number of players you want on the game server. It defaults to 100. The default `minimum-wait-seconds` is 5, so even an empty queue can have a short wait.
4. Run `/nordqueue reload`, then `/nordqueue health`.

## Permissions and priority

Give staff `nordqueue.admin` on Velocity for all commands below and the two above. Players need no permission to join the queue.

- `/nordqueue priority add Alex` gives Alex priority.
- `/nordqueue priority status Alex` checks it.
- `/nordqueue priority remove Alex` takes it away.

## Optional settings

- Edit `notice.properties` for reminders and `tab.properties` for the player list. Velocity supplies the server-list version label.
- To reject incompatible clients during login, set `minimum-client-protocol`, `maximum-client-protocol`, and the displayed `supported-client-versions` in `config.properties`. The default range adds no login restrictions.
- Edit `incompatible-client-message` for disconnects handled by NordQueue during PreLogin. Velocity can reject clients earlier, including clients below 1.13 with modern forwarding. Those messages are controlled by Velocity. It supports MiniMessage and the `<versions>` placeholder. The proxy console command `nordqueue reload` applies changes.
- In `actionbar.properties`, number messages from `message.1` to `message.20` without gaps. Try `message.1=Position <position> of <size>`. Set `interval-seconds` to change how often messages rotate.
- If you use NordBans, point `nordbans-database-path` to its readable `bans.db`. Relative paths start in `plugins/nordqueue`. An unreadable configured database can block entry. Check `/nordqueue health` if players cannot join.

## License

Current development on `main` is licensed under [GNU GPL v3.0 only](LICENSE). The latest published release remains available under the MIT License stated on its release page.
