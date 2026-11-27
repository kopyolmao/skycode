# OpenCode as the in-app agent

SkyCode's fork of CodeAssist adds **OpenCode** to the AI provider list. Pick it, give it the URL of an
`opencode serve` instance and the project's path on that machine, and the chat runs OpenCode's own agent
(read/edit/bash tools, sessions, permission prompts) on that server.

This is a remote agent, not an LLM endpoint:

- OpenCode owns the conversation and executes tools on the server.
- The app streams OpenCode's text, reasoning, tool calls, usage and permission requests into its chat UI.
- `Undo changes`, saved-chat history, plan/todo cards and file diffs are not wired for OpenCode turns
  (`shortcut` in `OpenCodeClient.kt`); use OpenCode's own session tools for those.

## Run the server

On a computer that can see the project:

```sh
cd /path/to/project
OPENCODE_SERVER_PASSWORD=choose-a-password opencode serve --hostname 127.0.0.1 --port 4096
```

The password is optional on a loopback-only server; without one, leave the app's password field blank.
The username is always `opencode`. The server prints its URL and, when no password is supplied, a random
one on each start.

To use it from a phone over USB instead of the network:

```sh
adb reverse tcp:4096 tcp:4096   # phone -> computer
```

Then the app's server URL is `http://127.0.0.1:4096`.

Running OpenCode on the phone itself (Termux) works too: start it inside a project directory the app can
also see, and use that same path in the app. Android's scoped storage may hide another app's private
project folder; a project in shared storage avoids that.

## Connect

1. Open the AI chat, tap the key icon, choose **OpenCode**.
2. Server URL: `http://127.0.0.1:4096` (or the computer's LAN address).
3. Project path on the server: absolute path to the same project, or blank when the server was started
   in that project. It is sent as the session's location.
4. Server password, if you set one.
5. Pick a model in the chat header. The list comes from `GET /api/model`; leaving it unpicked uses the
   server's default agent/model.

If the server restarts, its sessions are gone: start a new chat (`/clear`) so the app creates a fresh one.

The session is created with a permission ruleset that makes OpenCode ask before mutating tools, so the
app's Ask / Auto-accept / Plan-only mode decides every write (read-only tools are allowed through).

## What the app does on the wire

- `POST /api/session` — one session per app chat, at the configured directory.
- `POST /api/session/{id}/prompt` — each user message.
- `GET /api/event` — live text/reasoning/tool/usage/permission events, filtered to the session.
- `POST /api/session/{id}/permission/{requestId}/reply` — answered through the app's permission dialog.
- `POST /api/session/{id}/interrupt` — the chat's stop button.

## Security

The server uses HTTP Basic auth and plain HTTP. Do not expose it to the internet. Prefer `adb reverse`,
an SSH tunnel or Tailscale, and set a password when the port is reachable by more than this device.
OpenCode's tools run with the server user's privileges: point it only at projects you intend it to edit.

## Alternative: keep files on the phone

If the server cannot see the phone's project, enable the app's MCP server (**Use with Claude** screen) and
add it to the OpenCode config as a remote MCP server (`http://127.0.0.1:8765/mcp`, or the relay URL for a
hosted one). OpenCode then uses the app's read/write tools. Its built-in file tools still point at the
server's own filesystem, so deny the ones you do not want in `opencode.json`.
