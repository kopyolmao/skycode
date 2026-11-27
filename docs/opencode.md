# OpenCode as the in-app agent

SkyCode's fork of CodeAssist adds **OpenCode** to the AI provider list. Pick it, give it the URL of an
`opencode serve` instance, and the chat runs OpenCode's own agent on that server. The project itself stays
on the phone: the app hosts its project tools as a client MCP server, so OpenCode reads, searches and edits
the phone's project through SkyCode instead of the server's filesystem.

This is a remote agent, not an LLM endpoint:

- OpenCode owns the conversation and runs its model calls on the server.
- Project tools run in SkyCode on the phone, over an outbound WebSocket (`client-mcp`). No adb forward,
  relay or exposed port is needed.
- The app streams OpenCode's text, reasoning, tool calls, usage and permission requests into its chat UI.
- `Undo changes`, saved-chat history, plan/todo cards and file diffs are not wired for OpenCode turns
  (`shortcut` in `OpenCodeClient.kt`); use OpenCode's own session tools for those.

## Run the server

Any machine works; it does not need the project:

```sh
OPENCODE_SERVER_PASSWORD=choose-a-password opencode serve --hostname 127.0.0.1 --port 4096
```

The password is optional on a loopback-only server; without one, leave the app's password field blank.
The username is always `opencode`. The server prints its URL and, when no password is supplied, a random
one on each start.

If the server runs on another machine, reach it over Tailscale or an SSH tunnel and use
`http://127.0.0.1:4096` in the app. Do not expose the server to the internet without a password.

## Connect

1. Open the AI chat, tap the key icon, choose **OpenCode**.
2. Server URL: `http://127.0.0.1:4096` (or the tunnel's address).
3. Server project path: **leave blank**. The phone's project reaches OpenCode through SkyCode's MCP tools.
   Set a path only if you deliberately want OpenCode to work on a copy that exists on the server.
4. Server password, if you set one.
5. Pick a model in the chat header. The list comes from `GET /api/model`; leaving it unpicked uses the
   server's default agent/model.

If the server restarts, its sessions are gone: start a new chat (`/clear`) so the app creates a fresh one.

The app denies OpenCode's own file and shell tools for the session. MCP calls that change files go through
the app's permission dialog, so Ask / Auto-accept / Plan-only applies to every write.

## What the app does on the wire

- `GET /api/experimental/client-mcp?name=skycode` - a WebSocket that serves the phone project's tools
  (`read_file`, `write_file`, `list_dir`, `search_text`, diagnostics, build/run) as an MCP server.
- `POST /api/session` - one session per app chat, at the server's default location.
- `POST /api/session/{id}/prompt` - each user message, with a reminder naming the project and the MCP tools.
- `GET /api/event` - live text/reasoning/tool/usage/permission events, filtered to the session.
- `POST /api/session/{id}/interrupt` - the chat's stop button.

If the client-MCP socket cannot attach, the turn fails instead of letting OpenCode scan the server's
filesystem.

## Security

The server uses HTTP Basic auth and plain HTTP. Prefer a loopback server, an SSH tunnel or Tailscale, and
set a password when the port is reachable by more than this device. OpenCode's model sees project content
through the MCP tools; its built-in file, shell and web tools are denied for the session.
