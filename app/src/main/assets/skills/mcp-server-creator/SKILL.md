---
name: mcp-server-creator
description: Use when the user wants a new MCP server (new tools for the agent), wants to connect an existing MCP server, or asks to turn something (an API, a script, a database) into tools you can call.
---

# Create or add an MCP server

MCP servers give you new tools. Their tools show up as `mcp_<server>__<tool>` after `mcp_add_server`.

## A. Connect an existing server
1. Get the URL from the user (Streamable HTTP usually ends in `/mcp`, older servers in `/sse`) and any API key.
2. `mcp_add_server(name, url, headers={"Authorization": "Bearer <key>"})`
3. Read the tool list it returns. Use the tools in the next step.

## B. Create a new server on this phone (Python, runs in Termux)
1. Check Termux has Python: termux_run `python --version` (install with `pkg install -y python` if missing).
2. Pick a short name and a free port (8765, 8766, ...). Check what is already added with `mcp_list_servers`.
3. Copy the template: copy_path `sandbox/mcp_server_template.py` to `mcp/<name>/server.py`.
4. Edit `server.py` with edit_file / write_file:
   - set `SERVER_NAME`
   - delete the example note tools and write the user's tools with the `@tool(...)` decorator:
     ```python
     @tool("Convert Celsius to Fahrenheit", read_only=True, celsius=("number", "Temperature in °C"))
     def c_to_f(celsius):
         return celsius * 9 / 5 + 32
     ```
   - only the Python standard library is guaranteed (json, urllib.request, sqlite3, csv, datetime, os, re, subprocess...).
     If you need a package, `pip install <pkg>` in Termux first and check it imports.
   - store data next to server.py (see `DATA_FILE` in the template), never in /tmp.
   - tools return a string or anything JSON-serializable; raise an exception for errors.
5. Test it before adding (use the workspace path from your environment, Termux sees it under /storage/emulated/0):
   ```
   python -c "import ast;ast.parse(open('<path>/server.py').read())"
   (nohup python <path>/server.py --port 8765 > <path>/server.log 2>&1 &) ; sleep 2
   curl -s -X POST http://127.0.0.1:8765/mcp -H 'Content-Type: application/json' -d '{"jsonrpc":"2.0","id":1,"method":"tools/list"}'
   ```
   Fix errors from `server.log` until tools/list returns your tools.
6. Register it so it restarts automatically when needed:
   `mcp_add_server(name="<name>", url="http://127.0.0.1:8765/mcp", start_command="python <path>/server.py --port 8765")`
7. Call one of the new tools to prove it works, then tell the user the server name and its tools.

## C. Change a server later
Edit `server.py`, restart it in Termux (`pkill -f "<name>/server.py"`, then start again), then `mcp_refresh(name)`.

## Remote servers on the PC
A server running on the user's PC must listen on 0.0.0.0 and be reachable on the Wi-Fi, e.g. `http://192.168.1.20:8000/mcp`.
