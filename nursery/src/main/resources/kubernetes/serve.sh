#!/bin/sh
# usage: serve.sh <out>, with the token on stdin
# Serves <out>/image.tar and <out>/workspace.tar on port 8080, in the background, to requests bearing
# the token. Returns once that server is listening; fails if it cannot, as when the port is taken.
set -eu

out=$1
token=$(cat)
[ -n "$token" ] || { echo "serve.sh: no token on stdin" >&2; exit 1; }

server='
const fs = require("fs"), http = require("http"), crypto = require("crypto");
const out = process.argv[1];
const digest = value => crypto.createHash("sha256").update(value).digest();
let token = "";
process.stdin.on("data", data => token += data).on("end", () => {
    const wanted = digest("Bearer " + token.trim());
    http.createServer((request, response) => {
        if (!crypto.timingSafeEqual(digest(request.headers.authorization || ""), wanted)) {
            return response.writeHead(401).end();
        }
        if (request.url !== "/image.tar" && request.url !== "/workspace.tar") {
            return response.writeHead(404).end();
        }
        const file = out + request.url;
        response.writeHead(200, {"content-length": fs.statSync(file).size});
        fs.createReadStream(file).pipe(response);
    }).listen(8080, () => fs.writeFileSync(out + "/serve.ready", ""));
});
'
# Only the server started here writes this: asking the port would accept any answer.
rm -f "$out/serve.ready"
# A background command reads /dev/null unless given another input, hence the handover through fd 3.
printf '%s' "$token" | { exec 3<&0; setsid node -e "$server" "$out" <&3 3<&- >"$out/serve.log" 2>&1 & }

tries=0
until [ -e "$out/serve.ready" ]; do
    tries=$((tries + 1))
    if [ "$tries" -ge 100 ]; then
        cat "$out/serve.log" >&2
        exit 1
    fi
    sleep 0.1
done
