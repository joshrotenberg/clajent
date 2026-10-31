(ns clajent.http
  "HTTP as plain data over http-kit, with the same source on Babashka and the
  JVM. request is a bounded client that by default only reaches public https
  URLs, for URLs a model chose; serve! is a small server with plain request and
  response maps and server-sent events, bound to loopback by default; html-text
  reads the text of an HTML page. Nothing starts on require."
  (:require [clajent.internal.toolkit :as t]
            [clojure.string :as str]
            [org.httpkit.client :as client]
            [org.httpkit.server :as server]
            [org.httpkit.sni-client :as sni])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream InputStream]
           [java.net InetAddress InetSocketAddress URI UnknownHostException]
           [java.nio.charset Charset StandardCharsets]
           [java.util.concurrent Semaphore TimeUnit]
           [java.util.zip GZIPInputStream]))

;;;; Shared validation

(def ^:private token #"[!#$%&'*+.^_`|~0-9A-Za-z-]+")

(defn- headers! [headers argument]
  (when-not (and (map? headers)
                 (every? (fn [[k v]] (and (string? k) (re-matches token k) (string? v)
                                          (not (re-find #"[\r\n\u0000]" v))))
                         headers))
    (t/invalid! "Headers map names to string values without CR, LF or NUL" {:argument argument}))
  headers)

(defn- charset [content-type]
  (or (some->> content-type (re-find #"(?i)charset\s*=\s*\"?([^\s;\"]+)") second
               (#(try (Charset/forName %) (catch Exception _ nil))))
      StandardCharsets/UTF_8))

;;;; Address guard

(defn- ipv4-public? [[a b c]]
  (not (or (= a 0) (= a 10) (= a 127) (>= a 224)
           (and (= a 100) (<= 64 b 127)) (and (= a 169) (= b 254))
           (and (= a 172) (<= 16 b 31)) (and (= a 192) (= b 168))
           (and (= a 192) (= b 0) (= c 0)) (and (= a 198) (<= 18 b 19)))))

(defn- public-address?
  "False for unspecified, loopback, private, shared, link-local, multicast and
  reserved addresses, and for IPv6 forms that embed such an IPv4 address
  (mapped, NAT64, 6to4)."
  [^InetAddress address]
  (let [v (mapv #(bit-and % 0xff) (.getAddress address))
        zeros? (fn [from to] (every? zero? (subvec v from to)))]
    (if (= 4 (count v))
      (ipv4-public? v)
      (let [[a b] v]
        (cond (zeros? 0 12) false
              (and (zeros? 0 10) (= [255 255] (subvec v 10 12))) (ipv4-public? (subvec v 12))
              (and (= [0 0x64 0xff 0x9b] (subvec v 0 4)) (zeros? 4 12)) (ipv4-public? (subvec v 12))
              (= [0x20 0x02] [a b]) (ipv4-public? (subvec v 2 6))
              (= 0xfc (bit-and a 0xfe)) false
              (and (= a 0xfe) (>= b 0x80)) false
              (= a 0xff) false
              :else true)))))

(defn- resolve-host [host] (vec (InetAddress/getAllByName host)))

;; A lookup that times out cannot be cancelled, so its thread keeps a slot
;; until the lookup finishes. Stalled DNS then fills the slots and later
;; lookups wait for one, rather than each leaving another thread behind.
(def ^:private lookups (Semaphore. 16))

(defn- resolve-within
  "Resolve host on a daemon thread and wait at most ms, waiting for a lookup
  slot included; ::timeout when no slot frees up or the lookup is still
  running, which is abandoned, not cancelled."
  [host ms]
  (let [^Semaphore slots lookups
        begun (System/nanoTime)]
    (if-not (.tryAcquire slots (long ms) TimeUnit/MILLISECONDS)
      ::timeout
      (let [done (promise)
            thread (doto (Thread. ^Runnable
                                  (fn [] (try (deliver done (try {:addresses (resolve-host host)} (catch Throwable e {:error e})))
                                              (finally (.release slots))))
                                  "clajent-http-resolve")
                     (.setDaemon true))]
        (try (.start thread) (catch Throwable e (.release slots) (throw e)))
        (deref done (max 0 (- ms (quot (- (System/nanoTime) begun) 1000000))) ::timeout)))))

(defn- port-of [^URI uri]
  (let [port (.getPort uri)] (if (neg? port) (if (= "https" (.getScheme uri)) 443 80) port)))

(defn- origin [^URI uri] [(.getScheme uri) (some-> (.getHost uri) str/lower-case) (port-of uri)])

(defn- target!
  "Check one hop's URL against the guard and resolve it once. The address
  returned is the one http-kit connects to, so a second DNS answer cannot
  replace the checked one. The lookup gets at most remaining ms."
  [{:keys [allow-http? allow-private? timeout-ms]} url remaining fail!]
  (let [^URI uri (try (URI. url) (catch Exception e (fail! :refused (str "Not a URL: " url) {:reason :url} e)))
        scheme (.getScheme uri) host (.getHost uri)]
    (when-not (or (= "https" scheme) (and allow-http? (= "http" scheme)))
      (fail! :refused (str "Scheme not allowed: " scheme) {:reason :scheme} nil))
    (when (str/blank? host) (fail! :refused (str "URL has no host: " url) {:reason :url} nil))
    (let [resolved (resolve-within host remaining)
          addresses (cond (= ::timeout resolved)
                          (fail! :timeout (str "Resolving " host " took longer than the " remaining " ms left")
                                 {:timeout-ms timeout-ms} nil)
                          (instance? UnknownHostException (:error resolved))
                          (fail! :transport (str "Unknown host: " host) {} (:error resolved))
                          (:error resolved) (throw (:error resolved))
                          :else (:addresses resolved))]
      (when-let [^InetAddress blocked (when-not allow-private? (first (remove public-address? addresses)))]
        (fail! :refused (str host " resolves to a non-public address")
               {:reason :address :host host :address (.getHostAddress blocked)} nil))
      {:uri uri :address (InetSocketAddress. ^InetAddress (first addresses) (int (port-of uri)))})))

;;;; Client

(def ^:private ^:dynamic *address* nil)

;; http-kit calls the address finder on the thread that starts the request, so
;; the binding around client/request reaches it. Without one it fails closed.
(def ^:private http-client
  (delay (client/make-client
           {:address-finder (fn [_] (or *address* (throw (UnknownHostException. "clajent.http resolves every address"))))
            :ssl-configurer sni/ssl-configurer})))

(def ^:private request-defaults
  {:method :get :headers {} :connect-timeout-ms 10000 :timeout-ms 30000
   :max-bytes 4194304 :max-redirects 5 :allow-http? false :allow-private? false})

(defn- header-names [headers] (set (map str/lower-case (keys headers))))
(defn- header [headers lower-name] (some (fn [[k v]] (when (= lower-name (str/lower-case k)) v)) headers))
(defn- without-headers [headers names]
  (into {} (remove (fn [[k _]] (names (str/lower-case k)))) headers))

(defn- plan [options]
  (t/options! options (into #{:url :body} (keys request-defaults)))
  (let [request (merge request-defaults options)]
    (t/text! (:url request) :url)
    (when-not (#{:get :head :post :put :patch :delete :options} (:method request))
      (t/invalid! "method is one of :get :head :post :put :patch :delete :options" {:argument :method}))
    (headers! (:headers request) :headers)
    (when-let [set-by-client (some (header-names (:headers request)) ["host" "content-length" "transfer-encoding"])]
      (t/invalid! (str "headers may not set " set-by-client "; the client sets it for each hop") {:argument :headers}))
    (when-not (or (nil? (:body request)) (string? (:body request)))
      (t/invalid! "body is a string or nil" {:argument :body}))
    (t/integer! (:connect-timeout-ms request) 1 600000 :connect-timeout-ms)
    (t/integer! (:timeout-ms request) 1 3600000 :timeout-ms)
    (t/integer! (:max-bytes request) 0 67108864 :max-bytes)
    (t/integer! (:max-redirects request) 0 20 :max-redirects)
    (doseq [k [:allow-http? :allow-private?]]
      (when-not (boolean? (get request k)) (t/invalid! (str k " is a boolean") {:argument k})))
    request))

(defn- exchange!
  "One hop through http-kit, without following redirects. The body filter
  aborts the connection once more than :max-bytes arrive."
  [request address url method headers body remaining fail!]
  (let [value (try (deref (binding [*address* address]
                            (client/request {:url url :method method :headers headers :body body
                                             :client @http-client :follow-redirects false :keepalive -1
                                             :connect-timeout (min (:connect-timeout-ms request) remaining)
                                             :idle-timeout remaining :as :raw-byte-array
                                             :auto-compression? false
                                             :filter (client/max-body-filter (:max-bytes request))}))
                          remaining ::timeout)
                   (catch Exception e (fail! :transport (or (ex-message e) (.getName (class e))) {} e)))
        error (when (map? value) (:error value))]
    (cond
      (= ::timeout value)
      (fail! :timeout (str "No response within " (:timeout-ms request) " ms") {:timeout-ms (:timeout-ms request)} nil)
      error
      (case (.getName (class error))
        "org.httpkit.client.TimeoutException" (fail! :timeout (ex-message error) {:timeout-ms (:timeout-ms request)} error)
        "org.httpkit.client.AbortException"
        (fail! :too-large (str "Response body is larger than " (:max-bytes request) " bytes")
               {:max-bytes (:max-bytes request)} error)
        (fail! :transport (or (ex-message error) (.getName (class error))) {} error))
      :else value)))

(defn- read-prefix
  "Read at most limit bytes; :truncated? when the stream had more."
  [^InputStream in limit]
  (let [out (ByteArrayOutputStream.) chunk (byte-array 8192)]
    (loop []
      (let [n (.read in chunk)]
        (cond (neg? n) {:data (.toByteArray out) :truncated? false}
              (> (+ (.size out) n) limit) (do (.write out chunk 0 (int (- limit (.size out))))
                                              {:data (.toByteArray out) :truncated? true})
              :else (do (.write out chunk 0 n) (recur)))))))

(defn- body-data
  "Decode a gzip body up to :max-bytes. Any other content coding throws rather
  than come back as compressed bytes read as text."
  [request ^bytes raw headers fail!]
  (let [coding (some-> (get headers "content-encoding") str/trim str/lower-case)]
    (cond
      (or (zero? (alength raw)) (str/blank? coding) (= "identity" coding)) {:data raw :truncated? false}
      (#{"gzip" "x-gzip"} coding)
      (try (with-open [in (GZIPInputStream. (ByteArrayInputStream. raw))]
             (read-prefix in (:max-bytes request)))
           (catch java.io.IOException e (fail! :transport (str "Unreadable gzip body: " (ex-message e)) {} e)))
      :else (fail! :transport (str "Unsupported content encoding: " coding) {:content-encoding coding} nil))))

(defn- redirect-target [^URI uri location]
  (let [base (if (str/blank? (.getRawPath uri)) (.resolve uri "/") uri)]
    (str (.resolve ^URI base ^String location))))

(defn request
  "Make one HTTP request and return
  {:status :headers :body :bytes :truncated? :url :redirects :elapsed-ms}.
  Every status, 404 and 500 included, is a result. Header names are lowercase
  strings; http-kit joins a repeated header's values with newlines. :body is
  text in the Content-Type charset (UTF-8 by default); :bytes counts its bytes.
  :url is the final URL; :redirects lists {:url :status} for each redirect
  followed.

  Options: required :url; :method (:get), :headers (string to string, not
  Host, Content-Length or Transfer-Encoding), :body
  (string, sent in the Content-Type charset, UTF-8 by default),
  :connect-timeout-ms (10000), :timeout-ms (30000, for the whole
  call including DNS lookups and redirects), :max-bytes (4 MiB), :max-redirects (5; 0 returns
  redirect responses unfollowed), :allow-http? and :allow-private? (false).

  The guard refuses a URL that is not https, unless :allow-http?, and a host
  that resolves to an unspecified, loopback, private, shared, link-local,
  multicast or reserved address, unless :allow-private?. It checks every
  redirect target the same way, and connects to the address it checked.
  Redirects to another origin drop Authorization, Cookie and
  Proxy-Authorization; 301, 302 and 303 continue as GET without a body.

  The request asks for gzip unless :headers sets Accept-Encoding. A gzip body
  is decoded up to :max-bytes and keeps the prefix with :truncated? true when
  it decodes to more. Any other content coding throws :transport. http-kit
  cannot hand over a partial body, so a response whose body on the wire passes
  :max-bytes is aborted and throws.

  Throws ex-info with :kind :invalid-input for bad options, :refused (with
  :reason :scheme, :address or :url) for the guard, :timeout,
  :too-large, :too-many-redirects and :transport (connection, TLS, DNS and
  decoding failures). The data carries :url and :redirects so far. A request
  that times out is abandoned, not cancelled: http-kit closes it at its own
  idle timeout, and its body stays bounded by :max-bytes."
  [options]
  (let [request (plan options)
        begun (System/nanoTime)
        elapsed #(quot (- (System/nanoTime) begun) 1000000)
        initial (cond-> (:headers request)
                  (not ((header-names (:headers request)) "accept-encoding")) (assoc "accept-encoding" "gzip"))]
    (loop [url (:url request) method (:method request) headers initial
           body (some-> ^String (:body request) (.getBytes ^Charset (charset (header initial "content-type"))))
           redirects []]
      (let [fail! (fn [kind message facts cause]
                    (throw (ex-info message (merge {:kind kind :url url :redirects redirects} facts) cause)))
            remaining! #(let [ms (- (:timeout-ms request) (elapsed))]
                          (if (pos? ms)
                            ms
                            (fail! :timeout (str "No response within " (:timeout-ms request) " ms")
                                   {:timeout-ms (:timeout-ms request)} nil)))
            {:keys [uri address]} (target! request url (remaining!) fail!)
            response (exchange! request address url method headers body (remaining!) fail!)
            status (:status response)
            response-headers (update-keys (or (:headers response) {}) name)
            location (get response-headers "location")]
        (if (and (#{301 302 303 307 308} status) location (pos? (:max-redirects request)))
          (do (when (>= (count redirects) (:max-redirects request))
                (fail! :too-many-redirects (str "More than " (:max-redirects request) " redirects")
                       {:max-redirects (:max-redirects request)} nil))
              (let [next-url (try (redirect-target uri location)
                                  (catch Exception e (fail! :transport (str "Invalid redirect location: " location) {} e)))
                    get? (and (#{301 302 303} status) (not= :head method))
                    cross? (not= (origin uri) (origin (URI. next-url)))]
                (recur next-url (if get? :get method)
                       (cond-> headers
                         get? (without-headers #{"content-type"})
                         cross? (without-headers #{"authorization" "cookie" "proxy-authorization"}))
                       (when-not get? body)
                       (conj redirects {:url url :status status}))))
          (let [{:keys [data truncated?]} (body-data request (or (:body response) (byte-array 0)) response-headers fail!)]
            {:status status :headers response-headers
             :body (String. ^bytes data ^Charset (charset (get response-headers "content-type")))
             :bytes (alength ^bytes data) :truncated? truncated? :url url :redirects redirects
             :elapsed-ms (elapsed)}))))))

;;;; HTML text

;; Each pattern either fails within a few characters or matches through to its
;; end, an unclosed tag, element or comment running to the end of the input as
;; it does in HTML. No candidate scans ahead and then fails, so a page of
;; unterminated tags takes linear time.

(def ^:private hidden
  "Comments, script, style and noscript elements with their content, the tags
  of template and svg elements, and the text between them, in one pass so that
  whichever opens first decides how the text after it is read. A tag name ends
  at whitespace, / or >, so <script-widget> is not a script."
  #"(?is)<!--.*?(?:-->|\z)|<(script|style|noscript)(?=[\s/>]|\z)[^>]*+(?:>|\z).*?(?:</\1\s*+>|\z)|<(/?)(template|svg)(?=[\s/>]|\z)([^>]*+)(?:>|\z)|[^<]++|<")

(defn- without-hidden
  "html with comments and script, style, noscript, template and svg elements
  replaced by a space. template and svg nest: a closing tag closes the nearest
  open element of its name and those opened inside it, one with none open is
  ignored, and a self-closing svg opens nothing. A closing tag pops only what
  opening tags pushed, so this stays linear."
  [html]
  (let [open (volatile! []) counts (volatile! {})]
    (str/replace html hidden
                 (fn [[whole raw closing container attributes]]
                   (let [shown? (empty? @open)
                         tag (some-> container str/lower-case)]
                     (cond
                       (and tag (= "/" closing))
                       (when (pos? (get @counts tag 0))
                         (loop []
                           (let [top (peek @open)]
                             (vswap! open pop)
                             (vswap! counts update top dec)
                             (when (not= top tag) (recur)))))
                       (and tag (not (and (= "svg" tag) (str/ends-with? attributes "/"))))
                       (do (vswap! open conj tag) (vswap! counts update tag (fnil inc 0))))
                     (cond (or tag raw (str/starts-with? whole "<!--")) (if shown? " " "")
                           shown? whole
                           :else ""))))))

(def ^:private inline-tag
  #"(?i)</?(?:a|abbr|b|bdi|bdo|cite|code|data|del|dfn|em|font|i|ins|kbd|mark|q|s|samp|small|span|strike|strong|sub|sup|time|tt|u|var|wbr)(?:\s[^>]*+)?(?:/?>|\z)")

(def ^:private other-tag #"<(?:/?[A-Za-z]|!|\?)[^>]*+(?:>|\z)")

(def ^:private entities
  (merge
    ;; The HTML 4 Latin-1 names, U+00A0 to U+00FF in order.
    (zipmap (str/split "nbsp iexcl cent pound curren yen brvbar sect uml copy ordf laquo not shy reg macr
                        deg plusmn sup2 sup3 acute micro para middot cedil sup1 ordm raquo frac14 frac12 frac34 iquest
                        Agrave Aacute Acirc Atilde Auml Aring AElig Ccedil Egrave Eacute Ecirc Euml Igrave Iacute Icirc Iuml
                        ETH Ntilde Ograve Oacute Ocirc Otilde Ouml times Oslash Ugrave Uacute Ucirc Uuml Yacute THORN szlig
                        agrave aacute acirc atilde auml aring aelig ccedil egrave eacute ecirc euml igrave iacute icirc iuml
                        eth ntilde ograve oacute ocirc otilde ouml divide oslash ugrave uacute ucirc uuml yacute thorn yuml"
                       #"\s+")
            (map #(str (char %)) (range 0xA0 0x100)))
    {"shy" "" "amp" "&" "lt" "<" "gt" ">" "quot" "\"" "apos" "'"}
    (update-vals {"ensp" 0x2002 "emsp" 0x2003 "thinsp" 0x2009 "ndash" 0x2013 "mdash" 0x2014
                  "lsquo" 0x2018 "rsquo" 0x2019 "sbquo" 0x201A "ldquo" 0x201C "rdquo" 0x201D
                  "bdquo" 0x201E "bull" 0x2022 "hellip" 0x2026 "euro" 0x20AC "trade" 0x2122}
                 #(str (char %)))))

(defn- entity [[whole named decimal hex]]
  (let [code (cond decimal (parse-long decimal) hex (Long/parseLong hex 16))]
    (cond named (get entities named whole)
          (and code (<= 1 code 0x10FFFF) (not (<= 0xD800 code 0xDFFF))) (String. (Character/toChars (int code)))
          :else whole)))

(defn html-text
  "The readable text of an HTML document: comments and script, style,
  noscript, template and svg elements removed, nested template and svg
  elements included, inline tags (a, em, span and the like) dropped, other
  tags replaced by a space, common named and all numeric character references
  decoded, and whitespace collapsed to single spaces. An unclosed tag, element
  or comment drops the rest of the input. Regular expressions, not an HTML
  parser: the text is for reading and matching quotes, not for rendering.
  Time is linear in the input."
  [html]
  (when-not (string? html) (t/invalid! "html-text takes a string" {:argument :html}))
  (-> html
      without-hidden
      (str/replace inline-tag "")
      (str/replace other-tag " ")
      (str/replace #"&(?:([A-Za-z]+)|#([0-9]{1,7})|#[xX]([0-9A-Fa-f]{1,6}));" entity)
      (str/replace #"(?U)\s+" " ")
      str/trim))

;;;; Server

(def ^:private internal-error
  {:status 500 :headers {"content-type" "text/plain; charset=utf-8"} :body "Internal Server Error"})

(defn- report! [on-error ^Throwable error request]
  (when on-error
    (try (on-error {:error (t/error-data error) :request request}) (catch Throwable _ nil))))

(defn- response! [response]
  (when-not (map? response) (t/invalid! "A handler returns a response map" {}))
  (let [{:keys [status headers body]} response status (or status 200) headers (or headers {})]
    (t/integer! status 100 599 :status)
    (headers! headers :headers)
    (when-not (or (nil? body) (string? body)) (t/invalid! "A response body is a string or nil" {:argument :body}))
    (let [headers (update-keys headers str/lower-case)]
      {:status status :headers headers
       :body (.getBytes ^String (or body "") ^Charset (charset (get headers "content-type")))})))

(defn- sse-text [event]
  (let [e (if (string? event) {:data event} event)
        {:keys [data id retry]} e kind (:event e)]
    (when-not (and (map? e) (every? #{:data :event :id :retry} (keys e)))
      (t/invalid! "An event is a string or a map of :data :event :id :retry" {}))
    (when-not (or (nil? data) (string? data)) (t/invalid! "Event :data is a string" {:argument :data}))
    (doseq [[k v] [[:event kind] [:id id]]]
      (when-not (or (nil? v) (and (string? v) (not (re-find #"[\r\n\u0000]" v))))
        (t/invalid! "Event :event and :id are strings without CR, LF or NUL" {:argument k})))
    (when (some? retry) (t/integer! retry 0 Long/MAX_VALUE :retry))
    (str (when id (str "id: " id "\n")) (when kind (str "event: " kind "\n"))
         (when retry (str "retry: " retry "\n"))
         (str/join (map #(str "data: " % "\n") (str/split (or data "") #"\r\n|\r|\n" -1)))
         "\n")))

(defn- sse! [ring request response on-error]
  (let [sse (:sse response)
        {:keys [status headers]} (response! (dissoc response :sse))]
    (when-not (fn? sse) (t/invalid! ":sse is a function of an emit function" {:argument :sse}))
    (server/as-channel
      ring
      {:on-open
       (fn [ch]
         (when (server/send! ch {:status status
                                 :headers (merge {"content-type" "text/event-stream; charset=utf-8"
                                                  "cache-control" "no-cache"} headers)} false)
           (doto (Thread. ^Runnable
                          (fn [] (try (sse (fn emit! [event] (server/send! ch (sse-text event) false)))
                                      (catch Throwable e (report! on-error e request))
                                      (finally (server/close ch))))
                          "clajent-http-sse")
             (.setDaemon true)
             (.start))))})))

(defn- handle [{:keys [handler on-error]} ring]
  (let [request {:method (:request-method ring) :path (:uri ring) :query (:query-string ring)
                 :headers (:headers ring) :remote-addr (:remote-addr ring)
                 :body (when-let [^InputStream in (:body ring)]
                         (slurp in :encoding (.name (charset (get-in ring [:headers "content-type"])))))}]
    (try (let [response (handler request)]
           (if (and (map? response) (contains? response :sse))
             (sse! ring request response on-error)
             (response! response)))
         (catch Throwable e (report! on-error e request) internal-error))))

(defn serve!
  "Start an HTTP server and return {:host :port :url}; stop it with stop!.
  (handler request) gets {:method :path :query :headers :remote-addr :body}:
  :method a keyword, :query the raw query string or nil, :headers lowercase
  string names, :body the request body as text (Content-Type charset, UTF-8 by
  default) or nil. It returns {:status (200) :headers :body}, with a string or
  nil :body sent in the Content-Type charset (UTF-8 by default), or {:sse f}
  with optional :status and :headers for server-sent
  events: f runs on its own thread with an emit function that takes a string
  of data or a map of :data :event :id :retry, sends one event, and returns
  false once the client has gone. The stream ends when f returns.

  Options: required :handler; :host (\"127.0.0.1\"; another address must be
  given explicitly), :port (0 picks a free one), :max-body-bytes (1 MiB;
  larger request bodies get 413 before the handler runs), :on-error (called
  with {:error :request} when a handler or event function throws or returns
  something that is not a response; the client gets a 500)."
  [options]
  (t/options! options #{:handler :host :port :max-body-bytes :on-error})
  (let [{:keys [handler host port max-body-bytes on-error] :as server-options}
        (merge {:host "127.0.0.1" :port 0 :max-body-bytes 1048576} options)]
    (when-not (or (fn? handler) (var? handler)) (t/invalid! ":handler is a function" {:argument :handler}))
    (when-not (or (nil? on-error) (fn? on-error) (var? on-error))
      (t/invalid! ":on-error is a function" {:argument :on-error}))
    (t/text! host :host)
    (t/integer! port 0 65535 :port)
    (t/integer! max-body-bytes 0 16777216 :max-body-bytes)
    (let [s (server/run-server #(handle server-options %)
                               {:ip host :port port :max-body max-body-bytes :legacy-return-value? false})
          bound (server/server-port s)]
      (with-meta {:host host :port bound
                  :url (str "http://" (if (str/includes? host ":") (str "[" host "]") host) ":" bound)}
                 {::server s}))))

(defn stop!
  "Stop a server from serve!: it stops accepting, gives requests in flight
  grace-ms (100) to finish, then interrupts them. Open event streams close
  and their emit functions return false. True when this call stopped the
  server, false when it was already stopping."
  ([server] (stop! server 100))
  ([server grace-ms]
   (let [s (::server (meta server))]
     (when-not s (t/invalid! "Expected a server from clajent.http/serve!" {}))
     (t/integer! grace-ms 0 60000 :grace-ms)
     (if-let [stopped (server/server-stop! s {:timeout grace-ms})]
       (do (deref stopped (+ grace-ms 5000) nil) true)
       false))))
