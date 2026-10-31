# HTTP

`clajent.http` is HTTP as plain data over [http-kit](https://github.com/http-kit/http-kit),
with the same source on Babashka and JVM Clojure. `request` is a bounded
client, `serve!` and `stop!` a small server, and `html-text` reads the text of
an HTML page. Nothing starts on require: the client and its thread start on the
first `request`, and a server starts only in `serve!`.

## Client

```clojure
(require '[clajent.http :as http])
(http/request {:url "https://example.com/"})
;; => {:status 200 :headers {"content-type" "text/html; charset=UTF-8" ...}
;;     :body "<!doctype html>..." :bytes 1256 :truncated? false
;;     :url "https://example.com/" :redirects [] :elapsed-ms 182}

(http/request {:url "https://api.example.com/v1/items" :method :post
               :headers {"content-type" "application/json" "authorization" "Bearer ..."}
               :body "{\"name\":\"x\"}" :timeout-ms 60000})
```

Every HTTP status is a result; 404 and 500 do not throw. Header names are
lowercase strings, and http-kit joins a repeated header's values with
newlines. `:body` is text in the Content-Type charset (UTF-8 when there is
none) and `:bytes` counts its bytes. `:url` is the final URL and `:redirects`
lists `{:url :status}` for each redirect followed.

| Option | Default | Meaning |
| --- | --- | --- |
| `:url` | required | Absolute URL |
| `:method` | `:get` | `:get` `:head` `:post` `:put` `:patch` `:delete` `:options` |
| `:headers` | `{}` | String names to string values without CR, LF or NUL; not Host, Content-Length or Transfer-Encoding, which the client sets for each hop |
| `:body` | nil | String, sent in the Content-Type charset (UTF-8 by default) |
| `:connect-timeout-ms` | 10000 | Connecting, per hop |
| `:timeout-ms` | 30000 | The whole call, DNS lookups and redirects included |
| `:max-bytes` | 4 MiB | Response body cap, up to 64 MiB |
| `:max-redirects` | 5 | Up to 20; 0 returns redirect responses unfollowed |
| `:allow-http?` | false | Allow `http` URLs |
| `:allow-private?` | false | Allow hosts with non-public addresses |

Redirects (301, 302, 303, 307, 308) are followed by clajent, not by http-kit,
so each target passes the guard. 301, 302 and 303 continue as GET without the
body; 307 and 308 keep the method and body. A redirect to another origin
(scheme, host or port) drops `Authorization`, `Cookie` and
`Proxy-Authorization`.

### The guard

A URL a model chose can point anywhere, including services on the local
machine or network. By default `request`:

- refuses any scheme but `https`;
- resolves the host once and refuses it when any address is unspecified,
  loopback, private (10/8, 172.16/12, 192.168/16, fc00::/7), shared
  (100.64/10), link-local (169.254/16, fe80::/10), multicast, reserved, or an
  IPv6 form that embeds such an IPv4 address (mapped, NAT64, 6to4);
- connects to the address it checked, through http-kit's address finder, so a
  second DNS answer cannot replace it;
- checks each redirect target the same way.

`:allow-http? true` and `:allow-private? true` opt out, separately, for
trusted endpoints such as a local server. A refusal happens before any
connection.

### Bounds

`:timeout-ms` covers the whole call, each hop's DNS lookup included. When it
passes, `request` throws `:timeout` and abandons the lookup or exchange in
progress: neither can be cancelled, so a lookup finishes on its own daemon
thread and http-kit closes the connection at its own idle timeout, set to the
time that was left. At most 16 lookups run at once, across all requests, and
an abandoned lookup keeps its slot until it finishes; when DNS stalls, later
requests wait for a slot within their own `:timeout-ms` rather than start more
threads.

`request` asks for gzip unless `:headers` sets Accept-Encoding. A gzip body is
decoded up to `:max-bytes`; when it decodes to more, `:body` is that prefix and
`:truncated?` is true. A body in any other content coding, such as deflate or
br, throws `:transport` with `:content-encoding` rather than come back as
compressed bytes read as text. http-kit buffers each body and cannot hand over part of
one, so a body whose bytes on the wire pass `:max-bytes` aborts the
connection and throws `:too-large`.

### Errors

Failures throw `ex-info` with `:kind`, `:url` and the `:redirects` followed so
far:

| `:kind` | When |
| --- | --- |
| `:invalid-input` | An option is missing, unknown or malformed |
| `:refused` | The guard refused the URL; `:reason` is `:scheme`, `:address` (with `:host` and `:address`) or `:url` |
| `:timeout` | `:timeout-ms` passed, or http-kit's connect or idle timeout fired |
| `:too-large` | The body on the wire passed `:max-bytes` |
| `:too-many-redirects` | More redirects than `:max-redirects` |
| `:transport` | DNS, connection, TLS, malformed redirect or gzip failures, or an unsupported content coding (with `:content-encoding`) |

## Server

```clojure
(def server
  (http/serve! {:handler (fn [{:keys [method path body]}]
                           (case path
                             "/echo" {:status 200 :headers {"content-type" "text/plain"} :body body}
                             "/events" {:sse (fn [emit!]
                                               (emit! "hello")
                                               (emit! {:event "done" :id "1" :data "bye"}))}
                             {:status 404}))}))
;; => {:host "127.0.0.1" :port 53841 :url "http://127.0.0.1:53841"}
(http/stop! server)
```

The handler gets `{:method :path :query :headers :remote-addr :body}`:
`:method` a keyword, `:query` the raw query string or nil, `:headers` with
lowercase string names, and `:body` the request body as text (Content-Type
charset, UTF-8 by default) or nil. It returns `{:status :headers :body}` with
`:status` 200 by default and a string or nil `:body`, sent in the Content-Type
charset.

A response with `:sse` streams server-sent events. Its function runs on its own
thread with an emit function that takes a string of data or a map of `:data`,
`:event`, `:id` and `:retry`, sends one event, and returns false once the
client has gone or the server stopped. The stream ends when the function
returns. The response has `content-type: text/event-stream` and
`cache-control: no-cache` unless its `:headers` say otherwise.

| Option | Default | Meaning |
| --- | --- | --- |
| `:handler` | required | Function of a request map |
| `:host` | `"127.0.0.1"` | Address to bind; another address must be given explicitly |
| `:port` | 0 | 0 picks a free port; the result has the bound one |
| `:max-body-bytes` | 1 MiB | Larger request bodies get 413 before the handler runs; up to 16 MiB |
| `:on-error` | nil | Called with `{:error :request}` when a handler or event function throws or returns something that is not a response |

A handler that throws, or returns something that is not a response, gives the
client a 500. `stop!` stops accepting, gives requests in flight a grace period
(100 ms, or its second argument), then interrupts them; it returns true when
that call stopped the server and false when it was already stopping.

## HTML text

```clojure
(http/html-text "<p>This is <em>important</em>, see <a href=\"/x\">link</a>.</p>")
;; => "This is important, see link."
```

`html-text` removes comments and script, style, noscript, template and svg
elements, drops inline tags (`a`, `em`, `span` and the like) so punctuation
stays next to its word, replaces other tags with a space, decodes the Latin-1
and common punctuation names and every numeric character reference, and
collapses whitespace to single spaces. Comments and those elements are read in
one pass, so a `<!--` inside a script, or a `<script>` inside a comment, hides
nothing after it. Template and svg elements nest: a closing tag closes the
nearest open one of its name and any opened inside it, and a self-closing
`<svg/>` hides nothing. A tag name ends at whitespace, `/` or `>`, so a custom
element such as `<script-widget>` keeps its text. An unclosed tag, element or
comment drops the rest of the input, and time is linear in the input. It uses
regular expressions, not an HTML parser: the text is for reading and matching
quotes, not for rendering.

Runtime and version notes are in [PORTABILITY.md](PORTABILITY.md#http).
