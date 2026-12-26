// Smart HTTP for the repositories under /srv; a dumb server cannot answer a shallow clone.
const http = require("http");
const { spawn } = require("child_process");

http.createServer((request, response) => {
    const url = new URL(request.url, "http://git");
    const backend = spawn("git", ["http-backend"], {
        env: {
            PATH: process.env.PATH,
            GIT_PROJECT_ROOT: "/srv",
            GIT_HTTP_EXPORT_ALL: "1",
            PATH_INFO: url.pathname,
            QUERY_STRING: url.search.slice(1),
            REQUEST_METHOD: request.method,
            CONTENT_TYPE: request.headers["content-type"] || "",
            HTTP_CONTENT_ENCODING: request.headers["content-encoding"] || "",
            GIT_PROTOCOL: request.headers["git-protocol"] || "",
        },
        stdio: ["pipe", "pipe", "inherit"],
    });
    request.pipe(backend.stdin);

    // CGI: header lines, a blank one, then the body.
    let head = Buffer.alloc(0);
    const readHead = data => {
        head = Buffer.concat([head, data]);
        const end = head.indexOf("\r\n\r\n");
        if (end < 0) {
            return;
        }
        backend.stdout.off("data", readHead);
        let status = 200;
        for (const line of head.subarray(0, end).toString().split("\r\n")) {
            const [name, value] = line.split(/:\s*/, 2);
            if (name === "Status") {
                status = parseInt(value, 10);
            } else {
                response.setHeader(name, value);
            }
        }
        response.writeHead(status);
        response.write(head.subarray(end + 4));
        backend.stdout.pipe(response);
    };
    backend.stdout.on("data", readHead);
}).listen(8080);
