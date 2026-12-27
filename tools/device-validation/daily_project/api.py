"""Local order build ledger. Run by uml_daily with an inherited control pipe."""
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import select
import sqlite3
import sys


class Ledger(BaseHTTPRequestHandler):
    timeout = 3

    def log_message(self, *args):
        pass

    def reply(self):
        count, = db.execute("SELECT count(*) FROM builds").fetchone()
        data = json.dumps({"rows": count, "run": run}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        if self.path != "/health":
            return self.send_error(404)
        self.reply()

    def do_POST(self):
        if self.path != "/build" or mode != "new":
            return self.send_error(404)
        if self.headers.get("X-Run") != run:
            return self.send_error(403)
        try:
            length = int(self.headers["Content-Length"])
            if not 0 < length <= 256:
                raise ValueError
            record = json.loads(self.rfile.read(length))
            with db:
                db.execute("INSERT INTO builds VALUES (?,?,?)",
                           (record["seq"], record["full"], record["incremental"]))
        except (KeyError, TypeError, ValueError, sqlite3.Error):
            return self.send_error(400)
        self.reply()


if __name__ == "__main__":
    mode, run = sys.argv[1:]
    if mode == "new":
        db = sqlite3.connect("orders.db")
        with db:
            db.execute("CREATE TABLE identity(run TEXT PRIMARY KEY)")
            db.execute("INSERT INTO identity VALUES (?)", (run,))
            db.execute("CREATE TABLE builds(seq INTEGER PRIMARY KEY, full TEXT, incremental TEXT)")
    else:
        db = sqlite3.connect("file:orders.db?mode=ro", uri=True)
        if db.execute("SELECT run FROM identity").fetchall() != [(run,)]:
            raise ValueError("wrong ledger")
    with HTTPServer(("127.0.0.1", 0), Ledger) as server:
        print(json.dumps({"port": server.server_port, "venv": sys.prefix != sys.base_prefix}),
              flush=True)
        # EOF releases the listener even if the controlling process goes away.
        while True:
            readable, _, _ = select.select([server, sys.stdin], [], [])
            if sys.stdin in readable:
                break
            server.handle_request()
    db.close()
