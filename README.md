# SSH Gateway (MCP) for Claude Code / Claude Desktop

[![Build](https://github.com/xylo/ssh-gateway/actions/workflows/build.yml/badge.svg?branch=main)](https://github.com/xylo/ssh-gateway/actions/workflows/build.yml)
[![Java 25](https://img.shields.io/badge/Java-25-orange?logo=openjdk)](https://openjdk.org/projects/jdk/25/)
[![License: Apache 2.0](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)

A local gateway that lets Claude manage one or multiple remote servers – **you sit in the middle**:

- **multi-server support**: connect multiple remote servers through a single gateway instance; tools accept an optional/required `server` parameter, and `list_servers` lists all available servers
- every command is shown to you first: **Run**, **Run and hold output** (output is withheld until you review it) or **Reject** (with a reason sent back to Claude)
- output and file contents open in an editor with **Replace** (live highlighting of every match, optionally RegEx), **Always replace** (saves the rule server-specifically and applies it automatically from then on), **Search** (Ctrl+F, F3) and free-form editing
- file changes (`edit_file`, `write_file`) open `idea diff` plus an **Accept / Reject** dialog (with a text diff as a fallback)
- **sudo password prompt**: when a command uses `sudo`, the gateway checks authentication (`sudo -n -v`) and prompts you for the password if needed – your password is never exposed to Claude
- **file access with sudo**: if the SSH user lacks the permission for `read_file`, `list_dir`, `edit_file` or `write_file`, the gateway highlights this in the dialog and, once you approve, performs the operation via sudo
- follow-up questions: Claude can ask in chat or via the `ask_user` tool (dialog)

Java 25, Maven, JavaFX + RichTextFX, sshj.

## Architecture: two modes in one jar

On Windows (and partly on other systems too), child processes started by Claude Desktop don't get access to the
interactive desktop session – a JavaFX process started via stdio then can't show a window, without any visible
error. That's why the gateway runs as **two processes**:

| | UI application | Bridge |
|---|---|---|
| Started by | **you**, e.g. double-click or shortcut | Claude Desktop, via `claude_desktop_config.json` |
| Command | `java -jar ssh-gateway.jar` | `java -jar ssh-gateway.jar --bridge` |
| Contains | JavaFX, SSH connections, all approval dialogs | only stdio ↔ local socket byte forwarding |
| Runs in | your normal desktop session → dialogs appear | anywhere, doesn't need desktop access |

The UI application listens on `127.0.0.1:<bridgePort>` (default `51823`) and, on startup, writes a random token to
`~/.ssh-gateway/bridge.token`. The bridge reads that token, connects, and from then on only forwards bytes – it
doesn't understand MCP itself. Benefit: if you restart Claude Desktop, a new bridge simply reconnects; the UI
application (and the SSH connections) doesn't need to be restarted for that.

**Important:** the UI application must be running *before* you use it from Claude, and must keep running for the
whole session.

## Building and starting

```
mvn package
```

The jar contains the JavaFX natives of the build OS – build it on the machine it will run on.

**1. Start the UI application** (stays open, shows status and later the approval dialogs):
```
java -jar target/ssh-gateway.jar
```
Expected output: `ssh-gateway UI ready for ... / Waiting for bridge connections on 127.0.0.1:51823 ...`

**2. Connect Claude Desktop** – see below.

## Configuration

`~/.ssh-gateway/config.json` (alternative location: environment variable `SSHGW_HOME`), template: `config.example.json`.

```json
{
  "servers": {
    "web": {
      "host": "web.example.org",
      "port": 22,
      "user": "claude-ops",
      "keyFile": "/home/you/.ssh/id_ed25519_gateway"
    },
    "db": {
      "host": "db.example.org",
      "port": 22,
      "user": "db-admin",
      "keyFile": "/home/you/.ssh/id_ed25519_gateway"
    }
  },
  "defaultServer": "web",
  "ideaCommand": "idea",
  "defaultTimeoutSeconds": 120,
  "bridgePort": 51823
}
```

### Global & Server-Specific Settings

| Field | Scope | Meaning |
|---|---|---|
| `servers` | Global | Map of server identifier to server configuration (or list of server objects with `name`) |
| `defaultServer` | Global | Default server name used when the `server` argument is omitted in tool calls |
| `host`, `port`, `user` | Per Server | Target SSH connection (required: `host`, `user`; default port: `22`) |
| `keyFile` | Per Server | Private key file; if omitted: default key under `~/.ssh` |
| `knownHostsFile` | Per Server / Global | Default: `~/.ssh/known_hosts` (host must already be listed there → connect once via `ssh` first) |
| `ideaCommand` | Global | Default `idea`; on Windows e.g. `idea64.exe`/`idea.bat`; empty = disabled |
| `denyPaths` | Per Server / Global | Replaces default deny list (`.env`, `*.pem`, `.ssh/**`, `/etc/shadow` …); a server's list replaces the global one |
| `extraRiskPatterns` | Per Server / Global | Additional regexes that flag commands as suspicious in the dialog; global and server entries are combined |
| `blockedCommandPatterns` | Per Server / Global | Regexes; matching commands are rejected without a dialog; global and server entries are combined |
| `extraSensitiveWords` | Per Server / Global | Additional words (literal, case-insensitive, also inside identifiers) highlighted in the output review dialog (output containing them is always reviewed) besides the built-in ones (`password`, `secret`, `token`, `geheim` …); global and server entries are combined |
| `defaultTimeoutSeconds`, `maxOutputBytes`, `maxFileBytes` | Per Server / Global | Limits (default: 120 s / 1 MB / 512 KB); server values override global ones |
| `bridgePort` | Global | Local port between UI and bridge (default `51823`, `127.0.0.1` only) |
| `asyncResponseSeconds` | Global | If a tool call has not finished after this time (default `90`), Claude gets a job id and fetches the result later with `check_job` (avoids the client's fixed tool timeout of about 2 minutes); `0` = always wait for the result |

Passwords don't belong in `config.json`:
- Use `SSHGW_PASSWORD` or `SSHGW_PASSWORD_<SERVERNAME>` (e.g. `SSHGW_PASSWORD_DB`)
- Use `SSHGW_KEY_PASSPHRASE` or `SSHGW_KEY_PASSPHRASE_<SERVERNAME>` (e.g. `SSHGW_KEY_PASSPHRASE_WEB`)

### Server Data Isolation

Files and state are cleanly isolated per server under `~/.ssh-gateway/<SERVERNAME>/`:
- `~/.ssh-gateway/<SERVERNAME>/redactions.json` – server-specific replacement rules saved with "Always replace"
- `~/.ssh-gateway/<SERVERNAME>/audit.log` – log of actions and decisions on that server
- `~/.ssh-gateway/<SERVERNAME>/backups/` – backup copies of files before changes are applied on that server
- `~/.ssh-gateway/bridge.token` – local bridge authentication token (gateway-wide)

## Connecting Claude Desktop

`%APPDATA%\Claude\claude_desktop_config.json` (Windows) or the equivalent on macOS/Linux:

```json
{
  "mcpServers": {
    "ssh-gateway": {
      "command": "java",
      "args": [
        "-jar",
        "C:\\Users\\you\\path\\to\\ssh-gateway.jar",
        "--bridge"
      ]
    }
  }
}
```

If Claude Desktop can't find `java` on the PATH, use the full path to `java.exe` instead (`where java` in a console
shows it).

After saving, **fully** quit and restart Claude Desktop (not just close the window). Prerequisite: the UI application
is already running (see above).

## Connecting Claude Code

```
claude mcp add ssh-gateway --scope user -- java -jar /full/path/to/ssh-gateway.jar --bridge
```

Here too, the UI application must already be running separately.

To stop Claude from going around the gateway, add this to the project's `.claude/settings.json`:

```json
{
  "permissions": { "deny": ["Bash(ssh:*)", "Bash(scp:*)", "Bash(rsync:*)", "Bash(sftp:*)"] },
  "env": { "MCP_TOOL_TIMEOUT": "600000" }
}
```

`MCP_TOOL_TIMEOUT` (milliseconds) prevents a tool call from timing out while you're still reviewing it. Check this
value against the current Claude Code docs.

Where the tool timeout cannot be raised (e.g. Claude Desktop), the gateway answers calls that take longer than
`asyncResponseSeconds` (default 90 s) with a job id: the call keeps running (dialogs stay open), and Claude fetches the
state (`awaiting_user`, `running`, `awaiting_output_review`) or the result with the `check_job` tool. With `cancel_job`
Claude can cancel a job it no longer needs (a running command is aborted, an open dialog is closed). Job ids are random
tokens; results are returned only once and are discarded if not fetched within an hour.

## Behavior in detail

- **Sudo commands**: When Claude executes a command containing `sudo`, the gateway first checks whether sudo is 
  already unlocked (`sudo -n -v`). If not, a secure password dialog appears in the UI and unlocks sudo
  (`sudo -S -p '' -v`). The password is sent directly to the server's SSH session and is never exposed to Claude.
- **File tools with elevated privileges**: `read_file`, `list_dir`, `edit_file` and `write_file` first check (via
  `test -r/-w/-x` on the server) whether the SSH user may perform the operation itself. If not, the gateway asks
  before using sudo: for reading/listing, a dialog with a sudo warning asks you to approve the access; for writing,
  the diff dialog shows the sudo warning and accepting it writes the file via `sudo tee`. Reading uses
  `sudo head`, listing `sudo find` (GNU find). The sudo password is requested as for sudo commands.
  *Tip:* To avoid entering the password for every command, configure a cache timeout in `/etc/sudoers`
  (e.g. `Defaults:youruser timestamp_timeout=120, timestamp_type=global`). `timestamp_type=global` (or `kernel`)
  is recommended because non-interactive SSH exec sessions do not share a TTY.
- **Run** still applies the saved rules to the output. If a rule can't be evaluated (invalid regex/timeout), or if the
  output still contains sensitive words (see `extraSensitiveWords`) afterwards, the
  review dialog opens automatically.
- `read_file` and `list_dir` always go through the review dialog.
- The placeholder `*** SENSIBLE INFORMATION ***` is rejected in `edit_file`/`write_file`, so Claude can't write it
  into real files.
- Before writing, the gateway checks whether the file has changed on the server since it was read.
- If Claude Code/Desktop cancels a call, the open dialog closes.
- Multiple concurrent calls are shown one after another as dialogs.
- **If the UI application crashes or restarts**, the currently connected bridge loses its connection and exits.
  Claude Desktop/Code then needs to be reconnected (usually by restarting it) so a new bridge starts.

## Limitations

- The risk flagging and the regex-based redaction are aids, not a security boundary. The actual safeguard is a
  restricted server user (no root, sudo allow-list).
- Anything you approve for Claude is sent to the Anthropic API.
- Symlinks pointing to blocked paths are resolved and blocked; for commands (`run_command`), the deny list can only
  flag a possible match in the dialog, not enforce it.
- The local port is only reachable via `127.0.0.1`. On a multi-user machine, other locally logged-in users could
  theoretically try to connect; the token prevents that, as long as `bridge.token` isn't readable by other accounts
  (enforced via file permissions on Linux/macOS; on Windows, the default protection of the user profile applies).
