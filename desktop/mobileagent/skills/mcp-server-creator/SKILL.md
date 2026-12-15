---
name: mcp-server-creator
description: Use when the user wants a new MCP server (new tools for the agent), wants to connect an existing MCP server (a URL, or an npx/uvx/python command from a README), or asks to turn something (an API, a script, a database, a folder) into tools you can call.
---

# Create or add an MCP server

MCP servers give you new tools. Their tools show up as `mcp_<server>__<tool>` from your next step after `mcp_add_server`.
The user can see and manage them in Settings > MCP servers.

## A. Connect an existing server
- **Remote (URL)**: Streamable HTTP usually ends in `/mcp`, older servers in `/sse`.
  `mcp_add_server(name, url="https://…/mcp", headers={"Authorization": "Bearer <key>"})`
- **Local (command)**: most published servers run as a command, e.g. from their README's `"command"` and `"args"`:
  `mcp_add_server(name="files", command="npx -y @modelcontextprotocol/server-filesystem C:\\Users\\me\\Documents")`
  `mcp_add_server(name="fetch", command="uvx mcp-server-fetch")`
  Put API keys in `env={"API_KEY": "…"}`, never in the command. `npx` needs Node.js, `uvx` needs uv: check with run_command (`node --version`, `uv --version`) and tell the user what to install if it is missing. Do not install it yourself without asking.
- Read the tool list it returns. If it failed, the message has the server's error and its log file: read it and fix the cause.

## B. Create a new server on this PC (Python, standard library)
1. `mcp_list_servers` to see what exists, then `mcp_new_server(name)`. It writes `mcp/<name>/server.py` from the template and tells you which Python to use.
2. Edit `server.py` (read_file first, then edit_file / write_file):
   - delete the example note tools and write the user's tools with the `@tool(...)` decorator:
     ```python
     @tool("Convert Celsius to Fahrenheit", read_only=True, celsius=("number", "Temperature in °C"))
     def c_to_f(celsius):
         return celsius * 9 / 5 + 32
     ```
   - parameter types: string, number, integer, boolean, array, object. Add `"?"` style optional params by giving a default value in the function.
   - only the Python standard library is guaranteed (json, urllib.request, sqlite3, csv, datetime, pathlib, re, subprocess…).
     If you need a package, ask the user first, then `pip install` it with that same Python and check it imports.
   - store data next to server.py (see `DATA_FILE` in the template).
   - tools return a string or anything JSON-serializable; raise an exception for errors.
   - never `print()` to stdout in a stdio server; the template already redirects stray prints to stderr.
3. Test it: run_command `"<python>" "<path>\server.py" --selftest`. Fix errors until it lists your tools.
4. Register it with the exact command `mcp_new_server` printed:
   `mcp_add_server(name="<name>", command="\"<python>\" \"<path>\\server.py\"")`
   Mobile Agent starts it itself (stdio) and restarts it when the app starts.
5. Call one of the new tools to prove it works, then tell the user the server name and its tools.

## C. Change a server later
Edit `server.py`, run `--selftest`, then `mcp_refresh(name)` (this restarts a command server).

## D. Share a server with the phone app
The phone connects over Wi-Fi, so run the same file as HTTP on all interfaces:
`python server.py --host 0.0.0.0 --port 8765` → on the phone add `http://<PC IP>:8765/mcp`. Windows Firewall must allow that port: tell the user, do not change the firewall yourself.
