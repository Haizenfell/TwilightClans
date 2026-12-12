# TwilightClans 2.1.0

TwilightClans is a clan plugin for Java 26 and Paper 26.3. Servers in a network share clans, members, roles, experience and claim area budgets. MariaDB stores the data, Redis distributes changes, and the separate TwilightClaims plugin manages region boundaries and protection.

This guide covers the current implementation. See the [default configuration](src/main/resources/config.yml), [menu files](src/main/resources/menus), [Bukkit permissions](src/main/resources/plugin.yml) and [architecture decisions and verification history](DECISIONS_AND_QUESTIONS.txt).

## Contents

- [Features](#features)
- [Installation](#installation)
- [Your first clan](#your-first-clan)
- [Commands](#commands)
- [Permissions and roles](#permissions-and-roles)
- [PlaceholderAPI](#placeholderapi)
- [config.yml settings](#configyml-settings)
- [Safe reload](#safe-reload)
- [Messages](#messages)
- [Menu configuration](#menu-configuration)
- [Clan territory](#clan-territory)
- [Clan home](#clan-home)
- [XP and leaderboard](#xp-and-leaderboard)
- [Operations and diagnostics](#operations-and-diagnostics)
- [API for other plugins](#api-for-other-plugins)
- [Build](#build)

## Features

- Create clans, invite or kick members, transfer ownership and disband clans.
- Define roles with priorities and individual clan permissions.
- Use colored tags and a PlaceholderAPI prefix, and rename clans for free.
- Maintain one clan region across the network, share its area budget and buy additional blocks of area.
- Synchronize region owners, co-owners and members with TwilightClaims.
- Set a clan home through HuskHomes, with cross-server travel and CombatLogX checks.
- Earn clan XP from harvesting and transfer XP between clans in PvP. Cooldowns restrict repeated rewards for killing the same player.
- Toggle friendly fire, browse the XP leaderboard and customize inventory menus.
- Display player heads in menus and cycle through a clan's members once per second.
- Pass ownership automatically to an active member after a long period of owner inactivity.

The standard PlayerPoints plugin handles quanta. **1 PlayerPoint = 1 quantum.** Players pay from their personal balances. This version has no clan treasury, currency transfers, commissions or XP purchases. WalletAPI, Vault and XConomy are optional for the server and are not dependencies of TwilightClans.

## Installation

### Requirements

| Component | Purpose |
| --- | --- |
| Java 26, Paper 26.3 | Target runtime |
| TwilightClaims 2.1.0 | Required region plugin providing LinkedClaimsApi |
| WorldGuard and WorldEdit | Required by TwilightClaims, which builds against API versions 7.0.20 and 7.4.6 respectively |
| Standard PlayerPoints 3.3.5 | Required to handle quanta |
| MariaDB | Shared clan storage. The plugin has no embedded SQLite mode |
| Redis | Shared event stream and freshness checks for network data |
| HuskHomes | Optional. Required for clan homes. Built against API 4.11.1 |
| PlaceholderAPI | Optional. Required for `%tclans_*%`. Built against API 2.12.3 |
| CombatLogX | Optional. Checks whether combat prevents teleportation. Built against API 11.7 |

The API versions above identify the build dependencies. Compatibility with other versions has not been established.

### Network setup

1. Create a separate, empty MariaDB database for TwilightClans and provide access to Redis. TwilightClans creates its own tables inside the database.
2. On each Paper server, install TwilightClaims, its WorldGuard and WorldEdit dependencies, the standard PlayerPoints plugin and `TwilightClans.jar`. Add any optional integrations you plan to use.
3. Start the server once to generate the defaults under `plugins/TwilightClans/`, then stop it. Until the database connection is configured, asynchronous startup may fail and disable TwilightClans.
4. Point all nodes at the same clan database and use identical `redis.uri` and `redis.stream` values. Keep game rules and prices consistent across servers because each server reads its own configuration.
5. Check that each `server-id` is unique and grant the required Bukkit permissions. To share quanta across servers, configure network balance synchronization in PlayerPoints.
6. Configure the HuskHomes network separately for cross-server homes. Its server names are independent of the TwilightClans `server-id`.
7. Restart the servers. The log entry `TwilightClans ready, node=...` confirms startup. Use `/clan debug status` to check network health.

The example below uses automatic server IDs. All nodes use the same database and Redis addresses, and each node saves its own ID. To use names such as `eu` and `us`, prepare `config.yml` with those values **before the first startup**. If the server has already generated a UUID, leave the setting empty or enter the saved ID.

```yaml
server-id: ''
database:
  url: jdbc:mariadb://db.internal:3306/twilight_clans?connectTimeout=3000&socketTimeout=5000
  username: twilight_clans
  password: 'CHANGE_ME'
  pool-size: 8
redis:
  uri: redis://redis.internal:6379/0
  stream: twilight:clans:changes
```

Merge these settings into the default `config.yml` and keep its other sections. The database user needs permission to create and read tables and to insert, update and delete rows in the clan database.

### Server identity

Each **Paper server** needs a unique `server-id`. You can use `server-id: ''` on every node. On its first startup, each server generates a UUID in `plugins/TwilightClans/server-id`.

Subsequent startups read that file. If a nonempty ID in the configuration differs from the saved ID, startup fails with `Configured server-id differs from persistent identity`. Choose manual IDs such as `eu` and `us` before the first startup. Keep the identity file when moving an existing node. Give a new node its own identity file.

### Upgrading an older installation

The 2.0 release introduced a clean installation with a fresh database and configuration. The plugin supports schema version `2`. It refuses to start with an incompatible version. It neither migrates the old clan schema nor issues `DROP` against old tables.

Old managed clan regions from testing require separate cleanup in WorldGuard. Personal regions, TwilightClaims data and currency balances can be kept when setting up the new clan schema. If you use older currency forks that depend on WalletAPI, replace them with the standard plugins first.

Update TwilightClans and TwilightClaims together and perform a full restart when replacing JARs. Use `/clan reload` for TwilightClans menus, messages and reloadable settings. TwilightClaims manages its own configuration separately.

## Your first clan

With the required Bukkit permissions, run the following commands as a player.

```text
/clan create Twilight &aTW
/clan invite PlayerName
```

The invited player can accept with `/clan accept Twilight`. The following commands create a region, set the clan home, buy additional area and open the clan menu.

```text
/clan claim create 5
/clan home set
/clan claim buy 2
/clan
```

With the defaults, creating a clan costs 100 quanta. The clan starts with 150 XP and a budget of 5,000 blocks of area. A radius of 5 gives an 11 × 11 square covering 121 horizontal blocks. Two area packs add 300 blocks to the budget and cost the buyer 20 quanta. Use the TwilightClaims tool to expand the region itself.

## Commands

The primary command is `/clan`, with aliases `/clans` and `/tclans`. Angle brackets mark a required argument and square brackets mark an optional argument. Page numbers start at 1. Regular commands require a player. The console can run `admin`, `debug`, `reload` and `open`.

The tables show the suffix of each Bukkit permission. For example, `create` stands for `twilight.clans.create`. Every regular player command also requires `twilight.clans.use`. Reload has its own permission check.

| Command | Bukkit permission | Behavior and requirements |
| --- | --- | --- |
| `/clan` | `use` | Opens the main menu, or the guest menu for a player without a clan |
| `/clan help` | `use` | Displays the help text from `messages.help` |
| `/clan reload` | `reload` | Applies configuration, messages and menus. Available to the console and players with `twilight.clans.reload` |
| `/tclans open <player> <clan>` | `admin` | Opens a read-only clan roster for an online player on this server. Available to the console |
| `/clan create <name> <tag>` | `create` | Creates a clan using the player's quanta. The creator becomes the owner |
| `/clan invite <player>` | `invite` | Requires the clan permission `INVITE`, a free slot and a recipient who is online somewhere on the network |
| `/clan revoke <player>` | `revoke` | Revokes an invitation. Requires `INVITE` |
| `/clan accept [clan]` | `accept` | Accepts an invitation. Omit the clan only if exactly one invitation is active |
| `/clan decline [clan]` | `decline` | Declines an invitation, using the same selection rules as `accept` |
| `/clan members [page]` | `members` | Opens the members menu |
| `/clan permissions [page]` | `permissions` | Shows the player's own clan permissions |
| `/clan roles [page]`, `/clan role` | `roles` | Opens the roles menu |
| `/clan leave` | `leave` | Leaves the clan. The owner must transfer ownership first |
| `/clan kick <player>` | `kick` | Kicks a member. Requires `KICK` and the appropriate role priority |
| `/clan transferowner <player>` | `transferowner` | Transfers ownership to another member. Only the current owner can do this |
| `/clan rename <name>` | `rename` | Renames the clan for free. Requires `RENAME` |
| `/clan tag <tag>` | `tag` | Changes the tag for a fee. Only the owner can do this. Reusing the current tag incurs no charge |
| `/clan pvp` | `pvp` | Toggles friendly fire and notifies online clan members across servers. Requires `TOGGLE_PVP`. The clan can toggle once every five minutes |
| `/clan top [page]` | `top` | Shows the clan XP leaderboard |
| `/clan disband` | `disband` | Disbands the clan after confirmation. Only the owner can do this |
| `/clan confirm <token>` | `use` | Confirms disbanding. Checks the `disband` permission again |
| `/clan cancel [token]` | `use` | Cancels a pending confirmation |
| `/clan home`, `/clan home go` | `home` | Teleports to the clan home through HuskHomes |
| `/clan home set` | `home.set` | Saves a location inside the active region. Requires `SET_HOME` |
| `/clan home delete` | `home.delete` | Removes the saved home. Requires `SET_HOME` |
| `/clan home status` | `home.status` | Checks whether a home is set |
| `/clan claim`, `/clan claim info` | `claim` | Opens the main clan menu |
| `/clan claim create [radius]` | `claim.create` | Creates the clan's single region. Requires `MANAGE_CLAIM` |
| `/clan claim delete` | `claim.delete` | Requests region deletion immediately, without confirmation. Requires `MANAGE_CLAIM` |
| `/clan claim buy [count]` | `claim.buy` | Buys `count` area packs. Any member can pay from their personal balance. Defaults to one pack |
| `/clan claim show` | `claim.show` | Shows the boundaries. Run on the server that hosts the region |

Player arguments accept UUIDs or names. Names are looked up in the roster and the network presence records. A clan argument accepts the clan name or UUID. Clan names are unique regardless of case. Tags may contain spaces. Everything after the name in `create`, or after the `tag` subcommand, forms the tag.

When a player joins, the plugin rechecks the invitation, the available space and the sender's `INVITE` permission. A successful join removes the player's other invitations.

An invite confirms the target's name to the sender. The invited player sees the inviter, clan name and the commands to accept or decline. Accepting or declining also notifies the original inviter if online. Withdrawing an invitation notifies its recipient. Install the updated JAR on each Paper node for cross-server delivery.

The clan action and its chat notice are recorded in the same MariaDB transaction. Each node checks for notices addressed to its online sessions once per second. Chat notices expire after 60 seconds and are discarded when the intended session closes. The invitation itself remains usable for the configured `game.invite-seconds`, unless it is answered or invalidated earlier. A server stopping between collecting a notice and displaying it can lose that chat message.

### Managing roles

```text
/clan role set <player> <role-id>
/clan role create <role-id> <priority> <display name>
/clan role delete <role-id>
/clan role grant <role-id> <permission>
/clan role revoke <role-id> <permission>
/clan role rename <role-id> <display name>
/clan role priority <role-id> <priority>
```

`role set` requires the Bukkit permission `twilight.clans.roles.assign` and the clan permission `ASSIGN_ROLE`. All other changes to role definitions require `twilight.clans.roles.edit` and clan ownership.

Running `role create` with an existing ID replaces that regular role and clears its permissions. To edit an existing role, use `grant`, `revoke`, `rename` or `priority`.

### Administration and debugging

```text
/clan admin status
/clan admin rename <clan> <name>
/clan admin tag <clan> <tag>
/clan admin delete <clan> CONFIRM
/tclans open <player> <clan>
/clan debug [status]
/clan debug on
/clan debug off
/clan debug events
```

The console can run these commands directly. Players need `twilight.clans.admin` to use the administrative commands, even if they lack `twilight.clans.use`. Administrative name and tag changes are free. Administrative deletion requires the case-sensitive word `CONFIRM`. Omitting it displays the confirmation instructions.

`/tclans open <player> <clan>` opens the `roster.yml` screen for another player on the same Paper server. The command looks up the clan asynchronously in SQL by name or UUID. The recipient may have no clan and no `twilight.clans.use` or `twilight.clans.top` permissions. The command grants access only to this read-only view. Changing pages keeps the selected clan and Back closes the screen. The recipient cannot kick members, change roles or perform other management actions from this view. Closing the screen, disconnecting or reloading ends access. A late SQL result cannot reopen the view or carry it into a new player session. `/clan open` works the same way. Both forms target players on the current server.

`debug status` and `admin status` show the node, work queue, synchronization state, HuskHomes configuration, PlayerPoints availability and region handler. `debug on/off` toggles live output for the current player or console session. `debug events` prints the last 20 entries from an in-memory history of up to 200 events.

## Permissions and roles

### Bukkit permissions

All declared `twilight.clans.*` nodes have `default: false`, including `use` and `admin`. Grant the required nodes explicitly through your permissions manager. Clan ownership alone grants no Bukkit permissions.

Bukkit permissions authorize the command and the clan role authorizes the action. Clan owners also need Bukkit permissions. Players using regular commands need the corresponding permissions even if they have administrative access.

Parent nodes do not grant their children. For `/clan home set`, grant `twilight.clans.use` and `twilight.clans.home.set`. The separate `twilight.clans.home` permission allows the home command itself and is neither sufficient nor required for `home set`. The command tables above list the operation for each node. See the [complete permission declarations](src/main/resources/plugin.yml).

Opening the role editor through a menu also requires access to the roles screen through `twilight.clans.roles`. The plugin checks permissions again when a player performs an action, regardless of how the menu button appears.

### Clan permissions

| Permission | What it allows |
| --- | --- |
| `INVITE` | Invite players and revoke invitations |
| `KICK` | Kick members, subject to role priority |
| `ASSIGN_ROLE` | Assign permitted roles to members |
| `TOGGLE_PVP` | Toggle friendly fire within the clan |
| `SET_HOME` | Set and delete the clan home |
| `MANAGE_CLAIM` | Manage the clan region. A member with this permission becomes a region co-owner |
| `RENAME` | Rename the clan for free |
| `CONFIGURE` | Reserved. Appears in roles and currently grants no additional actions |

The clan owner has all clan permissions regardless of the role's `permissions` list. Only the owner can edit role definitions.

### Role hierarchy and succession

- A member with `ASSIGN_ROLE` who is not the owner can change roles only for members strictly below their own priority. The new role must also be strictly below their own priority.
- Only the owner can assign a role with `MANAGE_CLAIM`, change the role of someone who already has that permission, or kick that member.
- Players cannot kick themselves or the owner. A non-owner cannot kick members of equal or higher priority.
- Role IDs must match `[a-z0-9_-]{1,32}`. Display names must be nonempty and at most 32 characters long. Editable priorities range from −100000 to 100000. Regular roles must rank below `owner`. Each clan can have up to 64 roles, including the owner role.
- The `owner` role's display name can be changed. Its priority and permissions are fixed. Every clan must retain the owner role and at least one regular role.
- New members, former owners after a transfer, and members whose role is deleted receive the lowest-priority regular role. The lowest role ID breaks ties.
- Once the owner has been inactive for `game.inactive-days`, the plugin transfers ownership to an active member. It picks the highest priority, then the earliest join date, then the UUID to break any remaining tie. If no member qualifies, the current owner retains the clan. MariaDB presence records supply online status and last network activity.

New clans receive copies of the `roles` templates from the configuration. Later template changes apply to clans created after the change.

## PlaceholderAPI

TwilightClans registers its own `tclans` expansion when PlaceholderAPI is installed and enabled. No separate eCloud expansion is required.

| Placeholder | Result |
| --- | --- |
| `%tclans_prefix%` | Colored clan tag. This is the main prefix placeholder |
| `%tclans_tag%` | Alias of `%tclans_prefix%` |
| `%tclans_in_clan%` | The string `true` if the local cache contains a confirmed clan for the player, otherwise `false` |
| `%tclans_clan_tag%` | Colored clan tag only. Returns an empty string if no clan is available |
| `%tclans_clan_name%` | Clan name. Alias of `%tclans_name%`. Returns an empty string if no clan is available |
| `%tclans_name%` | Clan name, or an empty string if no clan is available |
| `%tclans_xp%` | Integer part of clan XP, or `0` if no clan is available |

If the local cache has no confirmed clan, `prefix` and `tag` try the **external** placeholder `%prefix_prefix%`. If it does not resolve, the result is an empty string. A recursion guard protects this lookup. The fallback has no separate configuration option. `%tclans_clan_tag%` always returns the clan tag or an empty string.

To test membership, compare `%tclans_in_clan%` with the text `true` or `false`. Expansion parameter names are case-insensitive. Without a player, `in_clan` returns `false` and the clan name and tag fields return empty strings. All placeholders use cached data. A pending or unconfirmed cache entry produces the same values as an unavailable clan.

Colored values use the legacy `§` format. Add brackets, spacing or other decoration in the consuming plugin or in the tag itself. Queries do not perform SQL lookups. An arbitrary offline player may have no cached value, and a value may be temporarily unavailable while the cache loads or after invalidation.

`messages.prefix` controls service messages independently of `%tclans_prefix%`. Clan messages and ordinary GUI text do not expand `%...%` placeholders. The target of a `head-...` material supports the head placeholders described under Menu configuration.

## config.yml settings

The server reads `plugins/TwilightClans/config.yml`. The tables below give the current defaults and the units for each time value. Apply reloadable settings with `/clan reload`. The Safe reload section lists the connection settings and other fields that require a restart.

### Server, database, workers and cache

| Key | Default | Purpose |
| --- | --- | --- |
| `server-id` | `''` | Persistent unique Paper node ID, up to 128 characters with no line breaks. An empty value generates a UUID in a separate file |
| `debug.enabled` | `false` | Enables live console diagnostics at startup. The in-memory history records events regardless of this setting |
| `database.url` | `jdbc:mariadb://127.0.0.1:3306/twilight_clans?connectTimeout=3000&socketTimeout=5000` | JDBC URL of the shared MariaDB database. The connect and socket timeouts in the default URL are 3,000 ms and 5,000 ms respectively |
| `database.username` | `twilight_clans` | Database user |
| `database.password` | `''` | Database password |
| `database.pool-size` | `8` | Maximum SQL connections per node. Integer ≥ 1 |
| `workers.threads` | `4` | Background threads for application and SQL operations. Integer ≥ 1. Network synchronization uses separate threads |
| `workers.queue-capacity` | `256` | Background task queue capacity. Integer ≥ 1. A full queue rejects the operation and sends the player the busy message |
| `cache.max-clans` | `2048` | Local clan cache capacity. Integer ≥ 1 |

The SQL pool also has a fixed connection acquisition timeout of 5,000 ms and a connection validation timeout of 2,000 ms. These are set in code.

### Redis

| Key | Default | Purpose and limits |
| --- | --- | --- |
| `redis.uri` | `redis://127.0.0.1:6379/0` | Shared Redis endpoint. Accepts the `redis://` and `rediss://` schemes |
| `redis.stream` | `twilight:clans:changes` | Shared change stream. Use a nonempty name of up to 128 characters |
| `redis.heartbeat-seconds` | `15` | Stream heartbeat interval in seconds, ≥ 1 |
| `redis.stale-seconds` | `45` | Maximum heartbeat age or lag before network data is considered stale. Must span at least two heartbeat intervals |
| `redis.retention-days` | `7` | Retention period for Redis stream events and published SQL outbox records. A positive number of days, at least as long as the stale timeout |
| `redis.batch-size` | `128` | Maximum events per read or publish batch, 1–512 |
| `redis.max-stream-entries` | `1000000` | Approximate maximum stream length, ≥ 1000 |
| `redis.socket-timeout-millis` | `8000` | Redis socket timeout, 6000–30000 milliseconds |

Redis trims the stream approximately. Event retention does not expire clans. Redis announces changes, and MariaDB holds the current roster, roles and area budget.

### Scheduled tasks

| Key | Default | Purpose |
| --- | --- | --- |
| `sync.reconcile-seconds` | `900` | Fallback interval for reconciling the network cache and clan data hosted on the node with SQL. Minimum 10 seconds |
| `sync.presence-seconds` | `15` | Refreshes SQL presence for online players and retries unconfirmed players. Seconds, ≥ 1 |
| `sync.presence-lifetime-seconds` | `60` | Lifetime of a presence record, 10–300 seconds. Set it longer than the refresh interval. The plugin does not enforce that relationship |
| `sync.harvest-flush-seconds` | `900` | Interval between writes of accumulated harvest XP to the database. Seconds, ≥ 1. XP is held in memory until written |
| `sync.inactivity-check-seconds` | `3600` | Interval between ownership succession checks. Seconds, ≥ 1 |
| `sync.claim-recovery-seconds` | `15` | Fallback interval for checking and recovering local clan regions, in seconds. The scheduler clamps values below 1 to 1 |

Ordinary changes wake the relevant workers immediately. The SQL outbox publisher has a fixed fallback interval of 250 ms. The leaderboard refreshes up to 100 clans every 30 seconds. Neither interval has a separate configuration key.

### Game rules and prices

| Key | Default | Purpose and accepted values |
| --- | --- | --- |
| `game.max-members` | `50` | Maximum clan size including its owner, 1–50 |
| `game.name-length` | `12` | Maximum clan name length, 1–64 |
| `game.tag-length` | `12` | Maximum visible tag length, excluding formatting codes, 1–64 |
| `game.creation-cost` | `100` | Cost to create a clan, paid in personal quanta. Integer ≥ 1 |
| `game.starting-xp` | `'150'` | Initial clan XP. Number ≥ 0 |
| `game.tag-cost` | `25` | Price the owner pays to change the tag. Integer ≥ 1 |
| `game.base-area` | `5000` | Initial horizontal area budget. Integer ≥ 1 |
| `game.area-increment` | `150` | Blocks of area per purchased pack. Integer ≥ 1 |
| `game.area-price` | `10` | Price per pack in personal quanta. Integer ≥ 1 |
| `game.invite-seconds` | `900` | Invitation lifetime in seconds, > 0 |
| `game.invite-cooldown-seconds` | `15` | Delay before the same clan can invite the same player again. Seconds, ≥ 0 |
| `game.inactive-days` | `30` | Days of owner inactivity before automatic succession becomes possible, > 0 |
| `game.pvp-xp` | `'0.1'` | XP transferred from the victim's clan to the killer's clan. Number ≥ 0 |
| `game.harvest-xp` | `'0.002'` | XP per qualifying mature crop. Number ≥ 0 |
| `game.antifarm-reset-hours` | `24` | Hours without a successful reward before the anti-farming cooldown returns to its initial level, > 0 |
| `game.antifarm-minutes` | `10,20,30,60,180` | Comma-separated positive integers in minutes. Each delay governs the next eligible reward for the same killer clan and victim UUID |

Initial XP and area are copied when the clan is created. Changes to `starting-xp` or `base-area` apply to new clans. Prices, area pack sizes and XP awards use the current settings on the node processing the operation.

XP supports up to three decimal places. Storage preserves the fractional part. The GUI and `%tclans_xp%` display the integer part. Use a decimal point, for example `'0.125'`. Set an XP award to zero to disable it. The prices `creation-cost`, `tag-cost` and `area-price` must be positive. A zero price causes a configuration error.

Clan names accept ASCII letters, digits and underscores, without spaces. Display preserves case and name uniqueness is case-insensitive. Tags accept printable ASCII, Cyrillic letters and digits, and formatting codes. Emoji, control characters, invisible characters and combining marks are rejected. The `tag-length` setting counts visible characters. The raw tag, including its color codes, is limited to 2,048 characters.

### Role templates

| Key | Meaning |
| --- | --- |
| `roles.<id>.name` | Display name of the role |
| `roles.<id>.priority` | Integer priority. Higher values rank above lower ones |
| `roles.<id>.permissions` | List of clan permissions from the table above. `'*'` grants all permissions |

The default templates are:

```yaml
roles:
  owner:
    name: Owner
    priority: 1000
    permissions: ['*']
  moderator:
    name: Moderator
    priority: 100
    permissions: [INVITE, KICK, ASSIGN_ROLE]
  member:
    name: Member
    priority: 0
    permissions: []
```

Define exactly one owner template with the ID `owner` and at least one regular role. IDs must match `[a-z0-9_-]{1,32}`, and each role needs a nonempty name. These templates supply initial roles for new clans. Use the commands or menus to edit roles in existing clans.

### Harvesting and PvP

| Key | Default | Purpose |
| --- | --- | --- |
| `harvest.worlds` | `[]` | Exact names of worlds where harvesting awards XP. An empty list includes all worlds |
| `harvest.crops` | `WHEAT`, `CARROTS`, `POTATOES`, `BEETROOTS`, `NETHER_WART`, `COCOA` | Exact crop Material names. The block must implement `Ageable` and be fully grown |
| `pvp.worlds` | `[]` | Worlds where kills transfer XP. An empty list includes all worlds |
| `pvp.fail-closed` | `true` | Blocks PvP between players when the network state is untrusted or either player's clan membership is unconfirmed |

Friendly fire protection and `fail-closed` apply in **all** worlds. `pvp.worlds` only filters XP transfers. With `fail-closed: false`, the protection uses the available cached data and still honors the clan's PvP toggle. See [XP and leaderboard](#xp-and-leaderboard) for XP rules.

### Integrations

| Key | Default | Behavior |
| --- | --- | --- |
| `integrations.claims.enabled` | `true` | Currently unused. TwilightClaims is required even with `false` |
| `integrations.claims.default-radius` | `0` | Default creation radius when the command has no radius argument. Positive values supply the radius directly. A value of 0 delegates to TwilightClaims' `claim.min-radius` |
| `integrations.claims.boundaries.corner` | `SHROOMLIGHT` | Regular boundary corners |
| `integrations.claims.boundaries.edge` | `CINNABAR` | Regular boundary edges |
| `integrations.claims.boundaries.selected-corner` | `SHROOMLIGHT` | Corner selected with the tool. Inherits the complete `corner` block state if omitted |
| `integrations.claims.boundaries.error-corner` | `SHROOMLIGHT` | Corners of an invalid or conflicting boundary. Inherits `corner` if omitted |
| `integrations.claims.boundaries.error-edge` | `CINNABAR` | Edges of an invalid boundary. Inherits `edge` if omitted |
| `integrations.claims.world-whitelist.enabled` | `false` | Checks the world against the allowlist when creating a clan claim |
| `integrations.claims.world-whitelist.worlds` | `[]` | Exact allowed world names. An enabled allowlist with no entries blocks creation everywhere |
| `integrations.huskhomes.enabled` | `true` | Activates the bridge when HuskHomes is installed and enabled. The bridge is required for `home set/go` |
| `integrations.huskhomes.require-cross-server` | `true` | Requires HuskHomes cross-server mode, a broker object, a nonempty server name and a MYSQL, MARIADB or POSTGRESQL database |
| `integrations.playerpoints.enabled` | `true` | Currently unused. PlayerPoints is required even with `false` |

TwilightClaims and PlayerPoints are required dependencies in `plugin.yml`. The HuskHomes check inspects its local configuration. It does not test connectivity to the broker or remote servers. Setting `require-cross-server: false` skips this check and still permits cross-server travel. `home status/delete` use stored data and work without the bridge.

Each `boundaries` field accepts either a block Material or a Minecraft BlockData string. This configuration uses a lit copper bulb for the corners:

```yaml
integrations:
  claims:
    boundaries:
      corner: 'minecraft:waxed_oxidized_copper_bulb[lit=true,powered=true]'
      edge: CINNABAR
      selected-corner: 'minecraft:waxed_oxidized_copper_bulb[lit=true,powered=true]'
      error-corner: SHROOMLIGHT
      error-edge: CINNABAR
```

Put comma-separated `key=value` pairs inside square brackets. For the bulb's lit appearance, `lit=true` is sufficient and `powered=true` is optional. Validation rejects air, items and invalid properties. The default file explicitly sets all five fields. To change both the normal and selected corners in that file, edit both `corner` and `selected-corner`.

The claim stores its boundary settings, including block states. Each player sees virtual blocks, with no changes to world blocks or world lighting. Set materials in the configuration. A successful `/clan reload` schedules synchronization of existing local claims with the new style. Showing the boundary again uses the updated block states.

### Optional settings omitted from the default YAML

| Key | Implicit default | Purpose |
| --- | --- | --- |
| `game.area-purchase-enabled` | `true` | Controls area purchases. Setting this to `false` rejects purchases with `FEATURE_NOT_CONFIGURED` |
| `server-name` | Current node ID | Additional server name in new claim metadata. The host identity and the HuskHomes server name have separate settings |

Add these to the appropriate section of `config.yml` if you want to override the defaults.

## Safe reload

```text
/clan reload
```

The console can run this command directly. Players need the dedicated `twilight.clans.reload` permission, which defaults to `false`. Clan owners and players with `twilight.clans.admin` also need that permission. `twilight.clans.use` is optional for this command. Reload applies to the local Paper node. Run it on each node when changing network-wide rules.

The command reads `config.yml` and all `menus/*.yml` files in the background and applies them together after validation, including `messages.*`. Invalid YAML, roles, settings, materials or BlockData, inventory sizes or slots cause the reload to fail. The entire previous configuration stays active.

Before applying changes, the plugin lets pending payments and actions finish and records accumulated harvests at the old XP rate. It pauses new clan changes, event XP awards and edits to clan claims while the reload is in progress. SQL work runs off the main thread. If the pending work and harvest writes take more than 30 seconds after validation, the reload fails. Purchases already in progress use the budget and price that applied when they began.

A successful reload closes open clan menus and cancels pending GUI input and disband confirmations. It removes the old handlers and replaces the periodic tasks. Reopen the menu to see the new configuration. Existing clans keep their members, purchased area and custom roles. Role templates and starting values apply only to new clans.

Changes to these settings require a full restart:

- `server-id` when changing the node's actual identity.
- All `database.*`, `redis.*`, `workers.*` and `cache.*` fields.
- `sync.reconcile-seconds` and `sync.presence-lifetime-seconds`.
- `integrations.huskhomes.*`. Pending teleports retain their access-check handler.

If one of these settings changes, the command reports the **names** of the settings and rejects the entire reload, including messages and menus. Password values stay out of the reply. Other `sync` intervals, game rules, prices, role templates, world filters, the clan boundary style and the world allowlist can be reloaded. Input timeouts and intervals must be within their valid ranges, even where earlier versions automatically clamped values.

Use a full server restart for JAR updates. The reload operates only on TwilightClans and preserves edited files on disk.

## Messages

Clan messages are under `messages` in the main configuration. Configure the claim tool and its own messages in TwilightClaims.

### Formatting

Templates support colors `&0`–`&f`, styles `&k`–`&o`, reset `&r` and hex colors `&#RRGGBB`. Use `&&` for a literal ampersand. MiniMessage markup and unknown `{variables}` appear literally. Each template supports the variables listed for its context.

`messages.prefix` defaults to `&7[&#34acc9⛨&7] &7` for normal messages and successful actions. Errors, declined or revoked invitations, cancellations, kicks, deletions and disband confirmations use the orange shield `&7[&#f06341⛨&7]`. Help and menu prompts receive the normal prefix automatically if they have none. Most other templates include their shield in the text. Edit those templates to customize individual prefixes.

On startup and `/clan reload`, the plugin recognizes the old green and red stock shields. It applies the new color for each message in memory, preserving custom wording and the file on disk. Custom prefixes and disabled messages keep their configured values.

### Keys

Keys below are relative to `messages.`. See the bundled [config.yml](src/main/resources/config.yml) for the default text.

| Key | Purpose and substitutions |
| --- | --- |
| `prefix`, `error-prefix` | Normal and error prefixes used by help and menu prompts as described above |
| `reload-started`, `reload-success`, `reload-busy` | Reload started, completed successfully, or is already in progress |
| `reload-failed` | Reload rejected. The previous settings stay active. `{reason}` gives a safe error category |
| `reload-restart-required` | Changes require a restart. `{keys}` lists the setting names |
| `loading` | Plugin is starting or temporarily unavailable |
| `busy` | Task queue is full |
| `player-only` | Operation requires a player |
| `no-permission` | Missing Bukkit permission |
| `menu-command-suggestion` | Clickable chat message from a `suggest:` menu button. `{command}` displays the suggested command |
| `invite-sent`, `invite-revoked` | Sent to the player who issued or withdrew the invitation. `{player}` is the invited player, `{clan}` the clan name |
| `invite-received`, `invite-revoked-notice` | Sent to the invited player. `{actor}` (alias `{player}`) identifies who sent or withdrew the invitation |
| `invite-accepted`, `invite-declined` | Sent to the player who answered the invitation to `{clan}` |
| `invite-accepted-notice`, `invite-declined-notice` | Sent to the original inviter. `{actor}` (alias `{player}`) identifies the player who answered |
| `clan-left`, `clan-disbanded`, `clan-renamed` | Confirms leaving, disbanding or renaming `{clan}`. A rename shows the new name |
| `member-kicked`, `ownership-transferred`, `role-assigned` | Actor confirmation for the affected `{player}`. Assignment also supplies `{role}` |
| `member-kicked-notice`, `ownership-transferred-notice`, `role-assigned-notice` | Sent to the affected online player with `{clan}` and `{actor}` |
| `tag-changed`, `tag-unchanged` | The new or current `{tag}`. A successful change supplies `{cost}` |
| `pvp-enabled`, `pvp-disabled` | Sent to each online member of `{clan}`, including the player who toggled friendly fire. `{actor}` (alias `{player}`) is that player's name |
| `pvp-cooldown` | Sent to a player attempting to toggle friendly fire during their clan's cooldown. `{time}` shows the remaining minutes and seconds, `{seconds}` the remaining whole seconds rounded up, and `{clan}` the clan name |
| `role-saved`, `role-deleted`, `role-renamed`, `role-priority-set` | `{role}` is the role ID. Saving supplies its display `{name}` and `{priority}`, renaming supplies `{name}`, and setting priority supplies `{priority}` |
| `role-permission-granted`, `role-permission-revoked` | Change to `{permission}` on `{role}` |
| `home-set`, `home-deleted` | Confirms the change to the home for `{clan}` |
| `area-purchased` | Purchase of `{count}` packs for `{cost}` quanta, adding `{area}` blocks to the total budget of `{limit}` |
| `error` | Error message containing `{reason}` |
| `created` | Clan created. Supports `{clan}` and `{cost}` |
| `help` | YAML list of lines for `/clan help` |
| `confirmation` | Disband prompt with `{confirm}` and `{cancel}` buttons. Also supports `{seconds}` and `{command}`, an alias for the confirm component |
| `confirmation-confirm`, `confirmation-cancel` | Clickable button labels |
| `confirmation-description` | Disband description and hover text. Use `{clan}` for the clan name. Older templates can use `{description}` |
| `confirmation-cancelled` | Confirmation cancelled |
| `confirmation-seconds` | Time to confirm disbanding, default 30 seconds, range 1–300 |
| `input-seconds` | Time to enter a role name or priority in chat, default 30 seconds, range 1–300 |
| `input-too-long` | A reply to a GUI prompt exceeds 128 characters |
| `integration-unavailable` | Could not start a teleport request |
| `teleport-started` | Request passed to HuskHomes. Defaults to `''` for silent submission. Completion happens separately |
| `teleport-rejected` | Access to the requested clan home could not be verified. HuskHomes reports its own native failures |
| `home-access-revoked` | Access to the home changed or could not be verified after warmup |
| `home-status-set`, `home-status-unset` | Whether the clan has a saved home |
| `admin-result` | Diagnostic output of `/clan admin status` in `{result}` |
| `admin-clan-renamed`, `admin-tag-changed`, `admin-clan-disbanded` | Administrative changes to `{clan}`. The tag change also supplies `{tag}` |
| `admin-error` | Administrative operation failed. Supports `{reason}` |
| `admin-delete-confirmation` | Instructions for confirming an administrative disband with `{command}` |
| `admin-help` | Administrative command help |
| `admin-open-usage` | Syntax for `/tclans open <player> <clan_name>` after an incorrect argument count |
| `admin-open-success` | Roster opened for the target player. Supports `{player}` and `{clan}`. Disabled by default (`null`) |
| `admin-open-target-offline` | The target `{player}` is offline on this Paper server |
| `payment-busy` | A previous paid action for this player is still in progress |
| `payment-unavailable` | PlayerPoints could not be reached |
| `payment-insufficient` | Debit declined, for example due to insufficient balance |
| `payment-uncertain` | An administrator needs to check the outcome after a debit |
| `errors.<CODE>` | Error descriptions for `{reason}`. A missing code falls back to `OPERATION_FAILED` |
| `no-clan`, `top-title`, `top-row`, `member-row` | Legacy entries in the default file. Current roster and leaderboard handlers use menus |

To suppress a clan message entirely, including its chat line, set its value to an unquoted YAML `null` or an empty string:

```yaml
messages:
  admin-open-success: null
```

Apply the change with `/clan reload`. In an existing configuration replace the previous `admin-open-success` text with `null`. New configurations already disable this message. Set a text value to enable the message again. Removing the key restores the bundled default. A quoted `'null'` is literal text.

After a JAR upgrade, existing configs automatically inherit missing message templates. Add the specific key under `messages` to customize it. Each side of an invitation has an independent setting. For example, `invite-sent: null` silences the sender's confirmation while preserving the recipient's `invite-received` message. The previous `success` key is no longer used.

This applies to `messages.*` text templates, including console replies. Disabling an individual `messages.errors.<CODE>` also suppresses the surrounding error message. Use `help: null` to disable help and `prefix: null` or `error-prefix: null` to remove the corresponding automatic prefix. Numeric `confirmation-seconds` and `input-seconds`, the entire `errors` section, GUI text and HuskHomes/TwilightClaims messages fall outside this rule.

The plugin inserts `messages.errors.*` descriptions as literal text. For example, change `messages.errors.AREA_LIMIT` to edit the explanation and `messages.error` to style the surrounding message.

| Codes | What to check |
| --- | --- |
| `NO_PERMISSION`, `OWNER_ONLY`, `ROLE_HIERARCHY` | Bukkit permissions, clan ownership and role priorities |
| `CLAN_FULL`, `ALREADY_MEMBER`, `INVITE_EXPIRED`, `SPECIFY_INVITATION` | Membership and active invitations |
| `CLAIM_ALREADY_EXISTS`, `CLAIM_NOT_SET`, `CLAIM_WRONG_SERVER` | The network-wide claim slot, claim existence and hosting server |
| `AREA_LIMIT`, `CLAIM_CONFLICT`, `INVALID_BOUNDS` | Area budget, overlap with other claims and claim geometry |
| `HOME_REQUIRES_CLAIM`, `HOME_OUTSIDE_CLAIM`, `HOME_CLAIM_SERVER` | Active claim and position of the home |
| `HUSKHOMES_NETWORK_NOT_READY`, `IN_COMBAT`, `COMBAT_INTEGRATION_UNAVAILABLE` | HuskHomes network settings and CombatLogX checks |
| `DATABASE_UNAVAILABLE`, `STALE_VERSION`, `OPERATION_FAILED` | Diagnostics, database connectivity and whether the open menu is current |

The error dictionary also contains codes that the current adapter does not expose through a user command.

## Menu configuration

Menu files live in `plugins/TwilightClans/menus/`.

| File | Purpose |
| --- | --- |
| `common.yml` | Shared labels, date formatting and appearance of unavailable buttons |
| `main.yml` | Main menu for clan members, 54 slots by default |
| `guest.yml` | Menu for players without a clan, 27 slots by default |
| `members.yml` | Member list |
| `assign.yml` | Additional member list with hints for assigning roles. Open it with `view:assign` |
| `roles.yml` | Role list |
| `permissions.yml` | The viewer's effective clan permissions |
| `role.yml` | Editor for the selected role |
| `top.yml` | Clan leaderboard |
| `roster.yml` | Read-only roster for a clan selected in the leaderboard or opened by an administrator |

The plugin creates missing files from the JAR. For existing files it fills in missing fields **in memory**. An explicit `items` section in `main.yml` or `guest.yml` defines the entire set of items, so removing a default button keeps it removed. The plugin reads menu layouts at startup and on a successful `/clan reload`.

### Shared settings in common.yml

| Key | Default | Purpose |
| --- | --- | --- |
| `formats.date` | `yyyy-MM-dd HH:mm` | Java date pattern for a member's join date |
| `formats.zone` | `UTC` | Java ZoneId, such as `Europe/Warsaw` |
| `formats.locale` | `en-US` | Language tag for date formatting |
| `labels.enabled` | `'&aEnabled'` | Enabled state label for `{pvp}` and `{state}` |
| `labels.disabled` | `'&cDisabled'` | Disabled state label for `{pvp}` and `{state}` |
| `labels.unknown-role` | `?` | Unknown role label |
| `labels.pvp-ready` | `Ready` | Value of `{pvp-cooldown}` when the clan can change friendly fire |
| `pvp-cooldown-lore` | `&7Available in &e{pvp-cooldown}` | Line added to the main menu's PvP button during cooldown. Set it to `''` to omit the automatic line |
| `disabled.material` | `GRAY_DYE` | Material for an unavailable button |
| `disabled.custom_model_data` | Omitted | Optional resource-pack model string for the disabled material |
| `disabled.color` | `'#888888'` | Name color and default lore color for an unavailable button. Must use `#RRGGBB` |
| `disabled.lore` | One line, `&7You do not have permission` | Complete lore for an unavailable button. Accepts a list of lines or a single string. A quoted empty string in the list adds a blank line. Use `[]` for no lore |
| `permission-labels.<PERMISSION>` | English names of the eight permissions | Labels in permission lists. Define one for every clan permission in the table above |

Values in `labels` and `permission-labels` accept the same colors as menu names and lore, including `'&aEnabled'` and `'&#f06341Disabled'`. A label with its own color uses it inside the placeholder. The surrounding text keeps its configured color. Lines in `disabled.lore` support menu variables and explicit colors, which take precedence over `disabled.color`.

### Fixed layouts in main.yml and guest.yml

Both files use `title`, `size` and `items`. Each `items.<id>` entry defines a button. Choose an ID for each item.

| Field | Purpose |
| --- | --- |
| `slot` | Zero-based slot, range or list of slots and ranges. Examples include `35`, `'45-53'` and `[0, '9-17', 26]` |
| `material` | An item Material, `basehead-<base64>`, a player head `head-...` or animated `head-clan_members`. Air and materials with no item form are invalid |
| `custom_model_data` | Optional, case-sensitive string stored at index 0 of `minecraft:custom_model_data.strings`. Also supported on fillers, list rows, navigation items and role buttons |
| `name` | Display name with colors and context variables |
| `lore` | YAML list of description lines |
| `hide_tooltip` | Hide the entire item tooltip on hover. Defaults to `false` |
| `item_flags` | Optional list of Bukkit item flags. `HIDE_ENCHANTS` hides the enchantment list and `HIDE_ATTRIBUTES` hides attribute lines such as attack damage and attack speed. The name and lore stay visible |
| `action` | Action on click. An empty string disables the action |
| `visible` | Whether to show the button. Defaults to `true` |
| `permission` | Optional **clan** permission such as `MANAGE_CLAIM` |
| `owner-only` | Restrict the button to the clan owner. Defaults to `false` |

Add a button like this alongside the other entries under `items` in the main menu:

```yaml
claim-show:
  slot: 35
  material: SHROOMLIGHT
  name: '&eShow boundaries'
  lore:
    - '&7Available area: &a{area-free}'
  action: command:clan claim show
```

If the viewer lacks the required permission, the button is gray and ignores clicks. Set `visible: false` to hide it completely. Hidden entries still undergo configuration validation. BlockData such as `[lit=true]` applies only to claim boundary blocks. Menu items use the material formats listed above.

### Resource-pack models

To display a custom book for unavailable buttons, set the disabled style in `menus/common.yml`:

```yaml
disabled:
  material: book
  custom_model_data: "gray_book"
```

In the resource pack, the book's item definition must select the model for the string `gray_book` at index 0. For a regular button, put `custom_model_data` next to that item's `material`. The plugin uses the model from the same style as the material. Omitting `disabled.custom_model_data` gives unavailable buttons the disabled material's default appearance.

Use a nonblank YAML string of up to 32,767 UTF-16 code units. Quote values such as `"123"` to keep them strings. Apply menu changes with `/clan reload`. [Minecraft item model definitions](https://www.minecraft.net/en-us/article/minecraft-java-edition-1-21-4)

In `menus/permissions.yml` and `menus/role.yml`, a permission row can use a different model for each state. For a pack that defines both models on `BOOK`, configure the row like this:

```yaml
styles:
  permission:
    material: BOOK
    enabled-material: BOOK
    enabled-custom-model-data: "green_book"
    disabled-material: BOOK
    disabled-custom-model-data: "gray_book"
    name: '&e{permission-name}'
    lore:
      - '&7State: &e{state}'
```

`enabled-custom-model-data` applies when the permission is granted and `disabled-custom-model-data` when it is absent. If either key is omitted, that state uses the row's `custom_model_data`. In the role editor, a row the viewer cannot edit uses the shared `disabled` style from `menus/common.yml`.

### Custom textures with basehead

For a head with a fixed texture, use the `basehead-` prefix followed by the Base64 texture value. For example:

```yaml
items:
  custom-head:
    slot: 0
    material: 'basehead-eyJ0ZXh0dXJlcyI6eyJTS0lOIjp7InVybCI6Imh0dHA6Ly90ZXh0dXJlcy5taW5lY3JhZnQubmV0L3RleHR1cmUvZDI0OTUyN2YwNjQ1YjQ2YWM0ZmQ3MDQ0YzdhNGJiMTg0YjNiMDNhNmE5OTgxNjkzNWMyYzVjOTdkOTRhOWQwMSJ9fX0='
    name: '&eCustom head'
```

The part after the prefix is a Base64-encoded JSON object containing `textures.SKIN.url`. This format works in every menu material field, including `material`, `enabled-material`, `disabled-material` and `disabled.material` in `common.yml`. Use it for fixed items, list rows, navigation, role buttons or fillers, including in `roster.yml`.

These heads support `name`, `lore`, `hide_tooltip`, multiple slots and actions just like other items. The plugin caches the prepared head with the menu configuration and clones it for display. Opening the menu requires no player profile lookup or image download by the server. Standard Material names work as before.

The value after `basehead-` is limited to 16 KiB and must decode as Base64, UTF-8 and valid JSON. The texture URL must use `http` or `https` on `textures.minecraft.net/texture/<hash>`, with 1–64 hexadecimal characters in the hash. Menu validation rejects invalid textures and arbitrary hosts. If validation fails during `/clan reload`, the previous menus and settings stay active.

### Player heads and animated member heads

Materials starting with `head-` use a player's skin. Add entries like these to an existing menu's `items` section:

```yaml
items:
  my-head:
    slot: 0
    material: 'head-%player_name%'
    name: '&e{player}'
  clan-heads:
    slot: 1
    material: head-clan_members
    name: '&eClan members'
```

| Format | Head displayed |
| --- | --- |
| `head-%player_name%` | The player viewing the menu. Works without PlaceholderAPI |
| `head-{player}` | The viewer, using the built-in menu variable |
| `head-Notch` | The player with the specified name |
| `head-<UUID>` | The player with the specified UUID |
| `head-{member-name}`, `head-{member-uuid}` | The member in that row in `members.yml`, `assign.yml` or `roster.yml` |
| `head-clan_members` | Each member of the displayed clan in sequence, including offline members |

By default, member rows in `members.yml`, `assign.yml` and `roster.yml` use each member's UUID to show their own head. This works without PlaceholderAPI:

```yaml
styles:
  member:
    material: 'head-{member-uuid}'
    name: '&e{member-name}'
```

On these three screens, older configurations with `styles.member.material: PLAYER_HEAD` also display each member's skin. The plugin converts that setting in memory when it loads the menu. Existing files and explicit `basehead-...`, `head-...` and other material choices keep their values. Restart the server after updating the JAR. Subsequent menu edits can be applied with `/clan reload`.

`%player_name%` always identifies the viewer, including when viewing another clan. With PlaceholderAPI installed, the plugin resolves other `%...%` placeholders in a `head-...` target. The result must be a valid player name or UUID. An unresolved target displays a plain head. These placeholders apply specifically to head targets. Names, lore and menu commands use the built-in variables documented below.

`head-clan_members` starts with the first member, advances every 20 ticks (one second at 20 TPS) and wraps back to the beginning. The order matches the roster, sorted by descending role priority, then name, then UUID to break ties. A leaderboard row or roster for another clan cycles through that clan's members. For an item without a specific clan, such as a general leaderboard button, it uses the viewer's current clan when available. If there is no eligible clan or the displayed clan has disbanded, the item shows a plain head.

The animation reads membership from a confirmed local cache or refreshes it asynchronously. Joins and departures appear after the refreshed roster arrives. The plugin combines refresh requests for other clans and caps them at 16 requests per refresh cycle per node. It updates slots in the open inventory, preserving the viewer's page and button handlers. Advancing a frame does not trigger an item action. Dynamic heads support `name`, `lore`, `hide_tooltip` and multiple slots.

The plugin takes skins from available profiles and caches. It loads missing skins through a dedicated, bounded background queue, keeping these requests off the game thread and SQL workers. It can retrieve an official player profile even on a backend running with online mode disabled behind a proxy.

Member heads use the member's UUID. A lookup through Mojang requires the official account UUID. An offline UUID will not resolve to a different account that happens to have the same name. A plain head may appear while the skin is loading or if its texture is unavailable. As soon as the skin arrives, the slot updates in place. Closing the menu, disconnecting or successfully reloading stops updates to that inventory. A late reply cannot reopen it. Static `basehead-...` textures require no profile lookup.

These formats work in all material fields: `material`, `enabled-material`, `disabled-material` and `disabled.material`. Apply changes with `/clan reload`. An invalid material rejects the entire new configuration.

### Fillers, hidden tooltips and multiple slots

Use `slot` to place the same item in multiple slots. It accepts an integer, a string containing a slot number or range, or a list mixing numbers and ranges. Both endpoints are inclusive, so `45-49` covers five slots. Slot numbering starts at 0. An inventory of size 54 accepts slots 0–53.

Add this filler alongside the other items in the menu:

```yaml
items:
  glass:
    material: GRAY_STAINED_GLASS_PANE
    name: '&f '
    hide_tooltip: true
    slot:
      - 45-49
      - 50-53
```

`hide_tooltip: true` uses Paper's native flag to hide the entire tooltip, including the name, lore and extra item information. Use a YAML boolean (`true` or `false`). A quoted `'true'` is a string. List row styles, navigation items and role editor buttons also support this flag. An empty `name` alone leaves the tooltip visible. See [Paper ItemMeta.setHideTooltip](https://jd.papermc.io/paper/26.3/org/bukkit/inventory/meta/ItemMeta.html#setHideTooltip(boolean)).

Use `item_flags` on those same items to hide selected tooltip details. Omit the field or use `[]` to keep the default details. An unknown flag causes `/clan reload` to reject the new menu configuration. [Paper item flags](https://jd.papermc.io/paper/26.3/org/bukkit/inventory/ItemFlag.html)

An item with a missing or empty `action` is a background filler and ignores clicks. All slots of an item with an action run that same action.

Fillers occupy otherwise empty slots. Buttons with actions take precedence regardless of their order in YAML. For example, if `main.yml` still has its disband button in slot 49, the glass above fills the other slots in 45–53 and keeps that button accessible. List contents, navigation and role editor buttons also take precedence. A filler can cover the entire screen, in which case occupied slots are skipped.

Two fillers cannot share a slot, and two static items with actions cannot share a slot. A filler may overlap an actionable item. Static buttons with actions on list screens must use slots outside the content area, navigation and built-in role actions. Static items in `roster.yml` must have no actions so that viewing another clan's roster remains read-only.

Validation rejects empty slot lists, duplicate slots in the same definition, reversed ranges such as `53-45`, negative or fractional indices, malformed ranges and out-of-bounds slots. A failed reload keeps the previous menus and settings.

### Button actions

| Value | Action |
| --- | --- |
| `view:main`, `view:guest` | Open the corresponding fixed screen |
| `view:members`, `view:assign`, `view:roles`, `view:permissions`, `view:top` | Open the first page of the list |
| `view:role` | Open the role editor using the selected ID supplied by the row handler in `roles.yml` |
| `command:clan ...` | Execute a command with the viewer's usual permissions. Commands normally close the menu. The main menu's `command:clan pvp` button keeps it open and refreshes the displayed state after the change succeeds. A leading slash is optional |
| `suggest:/clan ...` | Close the menu and send a clickable command suggestion. The player opens chat, clicks the message, edits the command and presses Enter to send it |
| `prompt:<text>` | Close the menu and print a hint. The player's next chat message goes through normally |

For example, this button gives the player a draft invitation. Quotes preserve the space after `invite` so the player can type a name immediately.

```yaml
items:
  invite:
    slot: 10
    material: IRON_SWORD
    name: '&eInvite a player'
    lore:
      - '&7Choose a player in chat'
    item_flags:
      - HIDE_ENCHANTS
      - HIDE_ATTRIBUTES
    permission: INVITE
    action: 'suggest:/clan invite '
```

Both `command:` and `suggest:` substitute `{member-uuid}`, `{role-id}`, `{clan-id}` and `{permission-id}` when available. For example, `suggest:/clan kick {member-uuid}` prepares a command for the selected member. Other variables stay literal in these two actions. Hints under `prompt:`, names and lore can use the normal variables for their context.

Use `view:role` on a role list row. An arbitrary button has no selected role ID. Configured commands run with the player's own permissions and cannot acquire console or administrative privileges from the menu.

### Lists and pagination

List files use `title`, `size`, `page-size`, `content-slots`, `navigation`, `styles` and an optional `items` section for static items and fillers. The `items` format matches `main.yml` and `guest.yml`, including `item_flags`, `hide_tooltip` and multiple slots. The defaults are:

- `size: 54`, `page-size: 45`, with content in slots `0`–`44`.
- `navigation.previous` in slot 45, `navigation.back` in 49 and `navigation.next` in 53.
- In `role.yml`, the rename, priority and delete buttons occupy slots 46, 47 and 48 respectively.

The inventory size must be a multiple of 9 from 9 to 54. Content slots must be unique and within the inventory. Set `page-size` between 1 and the number of content slots. Content, navigation and extra role actions must use distinct slots. The `slot` field for `navigation.previous/back/next` and `role-actions` also accepts lists and ranges. Each copy performs the same built-in action. Invalid materials, sizes, date settings, actions or slot conflicts prevent the menus from loading. Background fillers may cover these slots and appear only where the plugin has left a slot vacant.

Configure row styles under `styles.member` for `members/assign/roster`, `styles.role` for `roles` and `styles.permission` for `permissions/role`. The leaderboard uses `styles.first`, `styles.second`, `styles.third` and `styles.top`. `styles.empty` controls the empty-list item. Common style fields include `material`, `custom_model_data`, `name`, `lore`, `item_flags`, `hide_tooltip` and `action`. Permission rows also accept `enabled-material`, `disabled-material`, `enabled-custom-model-data` and `disabled-custom-model-data`.

Previous and Next always change the page, regardless of `action`. Back reads `navigation.back.action` except on the roster, where it returns to the original leaderboard page or closes the screen if an administrator opened it with `open`. Clicking a permission row in the role editor toggles the permission. Clicking a leaderboard row opens the selected clan's roster. The read-only roster ignores member row actions. These built-in handlers take precedence over the row style's `action`.

In `roster.yml`, `navigation.back.admin-name` labels the close button for a roster opened by an administrator. It defaults to `&eClose`. The normal `navigation.back.name` labels the button when returning to the leaderboard. Both use the material, lore and slot from `navigation.back`.

Members are ordered by descending role priority and then by name. Roles are ordered by descending priority and then by ID. By default, `assign.yml` shows hints for the role assignment commands.

### Menu variables

| Context | Variables |
| --- | --- |
| Any screen | `{player}`, `{creation-cost}`, `{tag-cost}`, `{area-price}`, `{area-increment}` |
| Available clan | `{name}`, `{clan-id}`, `{tag}`, `{xp}`, `{members}`, `{role}`, `{area}`, `{area-used}`, `{area-free}`, `{pvp}` |
| Main menu item | `{pvp-cooldown}` (for example `4:59`, or `Ready` when available) |
| List | `{page}`, `{pages}`, `{rank}`, all counted from 1 |
| Member row | `{member-name}`, `{member-uuid}`, `{member-role}`, `{member-joined}` |
| Role row or editor | `{role-id}`, `{role-name}`, `{role-priority}` |
| Permission row | `{permission-id}`, `{permission-name}`, `{state}` |
| Leaderboard row | `{rank}`, `{name}`, `{tag}`, `{xp}`, `{clan-id}` |

`{area}` is the total area budget. `{area-used}` is occupied area and `{area-free}` is the remaining allowance. `{pvp}` and `{state}` use `labels.enabled/disabled`. On a leaderboard row, name, tag and XP describe the clan shown in that row. The menu renderer supplies these variables independently of PlaceholderAPI.

In `menus/main.yml`, use `{pvp}` for the friendly-fire state and `{pvp-cooldown}` in the button's name or lore for the remaining time. For example, `name: '&eFriendly fire: {pvp} &7({pvp-cooldown})'` shows the countdown on the button itself. It updates every second while the menu is open. If the button has no cooldown placeholder, the menu adds `pvp-cooldown-lore` during the cooldown. Inventory titles are rendered when the menu opens.

Outside member rows, a plain `PLAYER_HEAD` creates a head with no assigned texture. In `styles.member.material` on `members`, `assign` and `roster`, it uses the member's UUID automatically for compatibility with older configurations. Use `basehead-<base64>` for a fixed texture, `head-...` for a specific player or `head-clan_members` to cycle through members. The plugin disables italics in item names, lore and titles, including nested colored tags.

### Role editor and chat input

`role.yml` defines `role-actions.rename`, `role-actions.priority` and `role-actions.delete`. Each accepts `slot`, `material`, `name`, `lore` and optional `visible`. Rename and priority also require `prompt`.

When changing a role name or priority, the editor takes the player's next chat message as private input. It accepts up to 128 characters without executing the reply as a command. Typing `cancel` in any letter case or leaving the server cancels the prompt. `messages.input-seconds` sets the time limit. The `prompt` field here asks for an actual reply. The `prompt:` button action simply prints a hint.

The clan owner needs the appropriate Bukkit permissions to edit roles and toggle permissions through the GUI. Only the name of the owner role can be changed. Deleting a regular role takes effect immediately without an extra confirmation. The final regular role is protected from deletion.

## Clan territory

### One claim per network

Each clan can hold one claim across all servers and worlds. A clan with a claim on US must release it before creating one on EU. The clan's MariaDB row records the host server, world, bounds and claim state. TwilightClaims links the clan to a persistent WorldGuard cuboid.

The states `CREATING`, `ACTIVE` and `DELETING` let interrupted operations resume after a failure. The slot stays occupied until the host confirms that the region has been removed, including when the host is unreachable or a request times out. This also prevents two servers from creating claims for the same clan at the same time.

`/clan claim create [radius]` creates a square centered on the player's position, spanning the full height of the world. Its horizontal area is `(2 × radius + 1)²`. If you omit the radius, Clans uses a positive `integrations.claims.default-radius`, falling back to `claim.min-radius` in TwilightClaims. TwilightClaims checks overlaps and geometry limits.

TwilightClaims provides the shovel editor, boundary previews, overlap checks, region messages and native region commands. Configure its tools, permissions, preview distance and boundary block spacing in TwilightClaims. Set the five clan boundary materials or block states in TwilightClans.

### Area budget and purchases

```text
Total budget = starting area + purchased blocks
Used area = horizontal area of the claim
Free area = total budget − used area
Purchase price = number of packs × game.area-price
Area added = number of packs × game.area-increment
```

A purchase on EU increases the space available to the clan's claim on US. The clan has its own budget, independent of the owner's and co-owners' personal TwilightClaims allowances. Members may buy area before creating a claim. To use the extra space in an existing claim, expand its boundaries with the TwilightClaims tool.

Any member with the Bukkit permission `twilight.clans.claim.buy` can buy area, including members without `MANAGE_CLAIM`. The `count` argument is a positive whole number of packs. The total price must fit the integer amount accepted by PlayerPoints.

### Members and access

- The clan owner is the primary owner of the region.
- Members with `MANAGE_CLAIM` become co-owners.
- All clan members automatically receive region membership. Changes to the roster, roles or ownership update region access.
- Co-owners may use TwilightClaims to trust up to 512 additional players per linked region. Manual trust is tracked separately, so removing it with `/untrust` preserves any access granted by clan membership.
- The clan roster determines the owner and co-owners. When network synchronization loses trust, native management of the clan region is suspended until Clans refreshes the data from SQL.

### Deletion

Deleting a claim releases its occupied area back to the clan's budget and clears its home location. The clan keeps its purchased budget. PlayerPoints payments are final. Once the old slot is free, the clan may create a new claim on any server.

Members can request deletion from another node. If the host is offline, it completes the physical removal on its next startup. The slot remains occupied until it confirms the removal. Disbanding a clan clears its roster, roles, XP and area budget without refunding quanta. An outstanding region cleanup request survives disbanding, and a deletion record lets the service discard late events.

## Clan home

`/clan home set` and `/clan home go` require HuskHomes and an active integration. Set the home on the server and in the world that hosts the clan's `ACTIVE` claim. All three coordinates must lie inside the region. If a resize puts the home outside the claim, the resize proceeds and Clans clears the home when it synchronizes the new bounds. Move the home inside the planned bounds first if you want to keep it.

Configure warmup, cancellation, cooldowns, teleport actions and prices in HuskHomes. TwilightClans adds no quanta fee for teleporting. The saved destination uses the HuskHomes server name, which is independent of the TwilightClans `server-id`.

The source server checks clan membership, the destination clan and home, Bukkit permissions, network trust and combat status before requesting the teleport and again after warmup. It cancels if access changes. HuskHomes accepting a request confirms submission only.

Clans detects CombatLogX automatically. Without CombatLogX there is no combat restriction on the clan home. When CombatLogX is present, it blocks the teleport while the player is in combat. If Clans cannot query the installed API, it denies the teleport with `COMBAT_INTEGRATION_UNAVAILABLE`.

`/clan home status` reports whether a destination is saved. It does not validate the route or region. `/clan home delete` clears the saved metadata. Both commands work with the HuskHomes integration disabled.

## XP and leaderboard

Clans track XP to three decimal places. PlayerPoints and clan XP are separate balances. Quanta cannot buy XP, and area purchases use quanta.

### Harvesting

Harvest XP requires a successful block break on a fully mature `Ageable` crop listed in `harvest.crops`. The player must be in `SURVIVAL` or `ADVENTURE`, with confirmed membership and trusted synchronization. Each block position counts at most once per tick. Natural growth, machines and immature crops earn no XP through this handler.

Clans accumulates harvest counts per clan in memory and writes them every `sync.harvest-flush-seconds` (900 seconds by default). The displayed XP can therefore lag behind harvesting. On a normal shutdown the server attempts a final write. A crash can lose the counts still held in memory. Retries of an existing SQL batch reuse its ID to prevent duplicate awards.

### PvP and repeat kills

When one clan member kills a member of another clan, exactly `game.pvp-xp` moves from the victim's clan to the killer's clan. The victim's clan must hold the full amount. The transfer requires confirmed membership, trusted synchronization and a world allowed by `pvp.worlds`. Kills within the same clan or involving a clanless player award no clan XP.

The repeat-kill cooldown follows the **attacking clan and the victim's UUID**. Switching killers within the clan preserves the cooldown. The first eligible kill pays immediately. By default, successive rewards require waits of 10, 20, 30, 60 and 180 minutes. Further rewards use the 180-minute wait. After 24 hours without a successful reward, the sequence resets. Configure these values with `game.antifarm-minutes` and `game.antifarm-reset-hours`.

New clans start with friendly fire disabled and can toggle it immediately. Each successful change starts a five-minute cooldown shared by the whole clan. The menu and `/clan pvp` use the same deadline across servers, including after a restart. Protection checks direct damage, projectile shooters, pet owners and TNT sources. It also filters harmful splash and lingering potion effects. Friendly-fire rules apply in every world, independently of the XP world list.

### Leaderboard

`/clan top` lists up to 100 active clans. It sorts by full XP in descending order, using UUID to break ties. The menu shows the integer part of XP. The cache refreshes every 30 seconds.

`menus/top.yml` has four row styles. `styles.first`, `styles.second` and `styles.third` apply to those positions across all pages. `styles.top` applies from fourth place onward and supplies any fields omitted from the other three styles. Existing files containing only `styles.top` use it at every rank. To customize them, add these entries under the existing `styles` section and run `/clan reload`:

```yaml
  first:
    material: GOLD_INGOT
    name: '&6{rank}. {name}'
  second:
    material: IRON_INGOT
    name: '&f{rank}. {name}'
  third:
    material: COPPER_INGOT
    name: '&#cd7f32{rank}. {name}'
```

Each place can also set its own `lore`, `custom_model_data`, `item_flags` and `hide_tooltip`. For example, `lore: []` removes the inherited lore for that place.

Click a clan to load its current roster from SQL and open `roster.yml`. A viewer with `twilight.clans.use` and `twilight.clans.top` can inspect names, roles and join dates, turn pages and return to the previous leaderboard page. This read-only view is available to clanless players and does not require the members permission. If the clan has disbanded, the viewer receives an error and returns to the leaderboard. A delayed SQL result cannot reopen a menu after close, logout or replacement during reload.

An administrator with `twilight.clans.admin` can open the same view for another player with `/tclans open <player> <clan>`. The recipient needs no leaderboard permissions. Closing an administrator-opened roster ends the view.

## Operations and diagnostics

### Data storage

| Data | Location |
| --- | --- |
| Clans, members, roles, XP, area budget, home location and global claim link | MariaDB tables named `tc_*` |
| Invitations, presence, repeat-kill counters and pending network events | The same MariaDB database |
| Physical region and local clan link | WorldGuard storage through TwilightClaims |
| Quanta balances | PlayerPoints storage |
| Change notifications | Shared Redis stream |
| Node ID and stream read position | `plugins/TwilightClans/server-id` and `plugins/TwilightClans/stream-cursor` |
| Configuration and menus | `plugins/TwilightClans/config.yml` and `plugins/TwilightClans/menus/*.yml` |

Back up the clan database, saved WorldGuard regions, PlayerPoints data and each node's persistent identity. Redis contains notifications, so a Redis backup alone cannot restore the underlying records. Preserve the identity when moving or renaming a node that hosts a region. There is no automatic command to migrate a clan region between hosts.

SQL and network operations run in the background. The server thread handles Bukkit and WorldGuard permissions and geometry. Single-server installations also require MariaDB and Redis.

### Troubleshooting

| Symptom | What to check |
| --- | --- |
| A menu is unavailable or a command is denied | Grant `twilight.clans.use` and the command's own permission. All Bukkit permissions default to false. |
| The clan owner cannot use a button | Check the Bukkit permissions for the screen and its command. Clan ownership alone grants neither. |
| The plugin disables itself during startup | Read the startup error. Check SQL access, schema version, the persistent `server-id`, network settings and menu structure and materials. |
| PvP is blocked unexpectedly | Check `/clan debug status`, Redis, SQL and confirmed presence. The default `pvp.fail-closed` setting blocks damage when the state is uncertain. |
| An area purchase raises the limit but the region stays the same size | Expand the region using the TwilightClaims tool to use the added budget. |
| Harvesting does not immediately increase XP | Check maturity, world, game mode, confirmed membership and `sync.harvest-flush-seconds`. |
| A prefix is temporarily empty or different | Check PlaceholderAPI and the confirmed local cache. The fallback comes from the external `%prefix_prefix%`. |
| A second region cannot be created | Check the single global slot. Its previous region may still be in creation or deletion. |
| Region deletion is pending on an offline server | Start the original host to complete the saved request. A timeout leaves the slot occupied. |
| Clan home is unavailable | Check HuskHomes cross-server, broker and database settings, the region and home coordinates, network trust and CombatLogX. |
| Changing the message prefix affects only some chat messages | Check for prefixes written directly into other `messages.*` templates. |

PlayerPoints and the clan database commit separately. If a clan action explicitly fails, Clans refunds the charge through the PlayerPoints API. If the SQL commit result is unknown or the operation was interrupted during shutdown, check the logs, balance and actual clan state before issuing a manual refund. Each node guards against repeated purchases by the same player locally. There is no distributed payment ledger.

Use `/clan debug status` and `/clan debug events` when reporting a problem. `/clan debug on` enables live output for the session without changing `debug.enabled` on disk. Output is length-limited and masks known password formats. Provide the relevant diagnostics without including configuration credentials.

### Previous verification

The verification log covers isolated SQL tests, TwilightClaims save failures and restarts on Paper, 41 checks of Clans with TwilightClaims and standard PlayerPoints, 37 boundary block-state checks, 68 reload and leaderboard roster checks, and 106 tooltip, filler and slot checks. The 41 integration checks also passed after reload was introduced, and the 68 reload and roster checks passed again on the filler build. [Decision and verification log](DECISIONS_AND_QUESTIONS.txt)

These runs used local infrastructure and player interface fixtures. They used no connected Minecraft client and did not measure 3,000-player load or EU–US network latency. Test fixtures and logs are kept outside the source tree.

The `basehead-` feature passed 65 Paper checks covering the exact profile texture, preservation of the original Base64, serialization, copied items, all material fields and rejection of invalid configurations on reload. The same build also passed the 106 tooltip, filler and slot checks.

Dynamic heads passed 64 Paper checks covering the viewer and clan context, frame and roster order, membership updates, buttons, the shared timer, and cleanup after close, logout and reload. That build also passed the 65 `basehead-` checks. The dynamic-head suite used prepared skin profiles.

The new placeholders and `/tclans open` passed 52 Paper checks with PlaceholderAPI 2.12.3, including the existing fallback, administrative permissions, viewing without `use` or `top`, and cancellation of stale requests. The same build passed the 64 dynamic-head checks using player and inventory fixtures.

## API for other plugins

Add TwilightClans to your plugin dependencies. Its read-only `com.tclans.api.ClansApi` service becomes available through the Bukkit services manager when startup completes. Pass the player's UUID to look up their clan. [ClansApi.java](src/main/java/com/tclans/api/ClansApi.java)

```java
ClansApi api = Bukkit.getServicesManager().load(ClansApi.class);
if (api != null) {
    api.findPlayerClan(playerId).thenAccept(found -> {
        found.ifPresent(clan -> {
            // Read clan.name(), clan.tag(), clan.xp() or clan.areaLimit() here.
            // Schedule Bukkit work on the server thread using your plugin's scheduler.
        });
    });
}
```

| Method | Result |
| --- | --- |
| `findClan(UUID clanId)` | `CompletionStage<Optional<ClanView>>` |
| `findPlayerClan(UUID playerId)` | `CompletionStage<Optional<ClanView>>` |

`ClanView` exposes `clanId`, `name`, the raw `tag`, `ownerId`, `version`, `status`, exact `BigDecimal xp`, `areaLimit`, and the `members` and `roles` maps. Region bounds, home location and a separate purchased-area value are outside this view.

`Member` contains `playerId`, `name`, `roleId`, `joinedAt` and `lastSeen`. Timestamps are milliseconds since the Unix epoch. `Role` contains `id`, `name`, `priority`, `permissions` and `owner`. The collections are immutable. The API returns the tag in its stored format. PlaceholderAPI formats the legacy prefix separately.

API lookups run asynchronously. Handle an empty result and exceptional completion. A stopped service returns a failed stage. Calling `join()` or `get()` on the server thread blocks it. Use the public API for lookups. The internal `ClanService` is not a public interface for payments or claim management.

Install the TwilightClans artifact in a Maven repository available to your consuming project. Use the coordinates `com.tclans:TwilightClans:2.1.0` with Maven scope `provided` so the server supplies the API classes at runtime.

## Build

Use JDK 26 and an installed copy of Apache Maven. This single-module project builds with Maven 3.10.0. Set `JAVA_HOME` to JDK 26 if your default Java installation differs. A first build needs repository access to download dependencies.

From the TwilightClans directory, with the TwilightClaims 2.1.0 source checked out alongside it, run:

```sh
mvn -f ../TwilightClaims/pom.xml clean install
mvn clean package
```

The first command installs the TwilightClaims dependency with its `api` classifier. If it is already available in your Maven repository, only the second command is needed. The same commands work in Windows terminals with Maven on the path.

| Server plugin | Build artifact (relative to the TwilightClans directory) |
| --- | --- |
| TwilightClans | `target/TwilightClans.jar` |
| TwilightClaims | `../TwilightClaims/target/TwilightClaims-2.1.0.jar` |

Deploy the two server plugin JARs. `TwilightClaims-2.1.0-api.jar` supplies compile-time classes for integrations. `original-TwilightClans.jar` is Maven's intermediate JAR before dependencies are bundled.

Use `mvn clean install` to publish TwilightClans to your local Maven repository. Restart the servers after upgrading plugin JARs. Use `/clan reload` to apply supported configuration changes.
