(ns clajent.http-test
  (:require [clajent.http :as http]
            [clajent.tools-test-support :refer [error-data]]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [org.httpkit.server :as hk])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream]
           [java.net InetAddress Socket]
           [java.util.concurrent Semaphore]
           [java.util.zip GZIPOutputStream]))

;; Local servers listen on 127.0.0.1 over plain HTTP, so requests to them opt
;; out of the guard. Guard tests use IP literals and localhost: no DNS lookup
;; leaves the machine and nothing connects.
(def local {:allow-http? true :allow-private? true})

(defn with-server [options f]
  (let [server (http/serve! (if (fn? options) {:handler options} options))]
    (try (f server) (finally (http/stop! server 0)))))

(defn echo [request] {:status 200 :headers {"content-type" "text/plain; charset=utf-8"} :body (pr-str request)})

(defn get! [server path & {:as options}]
  (http/request (merge local {:url (str (:url server) path)} options)))

(defn gzip ^bytes [^String text]
  (let [out (ByteArrayOutputStream.)]
    (with-open [z (GZIPOutputStream. out)] (.write z (.getBytes text "UTF-8")))
    (.toByteArray out)))

(deftest request-returns-plain-data-for-every-status
  (with-server
    (fn [request]
      (case (:path request)
        "/missing" {:status 404 :body "no"}
        "/broken" {:status 503 :headers {"Retry-After" "1"} :body "later"}
        (echo request)))
    (fn [server]
      (let [r (get! server "/echo?q=1" :method :post :body "λ body" :headers {"Content-Type" "text/plain; charset=utf-8"})
            seen (read-string (:body r))]
        (is (= 200 (:status r)))
        (is (= #{:status :headers :body :bytes :truncated? :url :redirects :elapsed-ms} (set (keys r))))
        (is (= {:method :post :path "/echo" :query "q=1" :body "λ body"}
               (select-keys seen [:method :path :query :body])))
        (is (= "gzip" (get-in seen [:headers "accept-encoding"])))
        (is (= (count (.getBytes ^String (:body r) "UTF-8")) (:bytes r)))
        (is (= "text/plain; charset=utf-8" (get-in r [:headers "content-type"])))
        (is (every? string? (keys (:headers r))))
        (is (= [false [] (str (:url server) "/echo?q=1")] [(:truncated? r) (:redirects r) (:url r)]))
        (is (nat-int? (:elapsed-ms r))))
      (is (= [404 "no"] ((juxt :status :body) (get! server "/missing"))))
      (is (= [503 "1"] ((juxt :status #(get-in % [:headers "retry-after"])) (get! server "/broken"))))
      (is (= ["" 0] ((juxt :body :bytes) (get! server "/missing" :method :head)))))))

(deftest request-validates-options-before-any-connection
  (doseq [bad [nil {} {:url ""} {:url 1} {:url "https://example.com" :method :trace}
               {:url "https://example.com" :headers {"bad name" "v"}}
               {:url "https://example.com" :headers {"x" "a\r\nInjected: 1"}}
               {:url "https://example.com" :headers {:x "v"}}
               {:url "https://example.com" :headers {"Host" "other.example"}}
               {:url "https://example.com" :headers {"content-length" "1"}}
               {:url "https://example.com" :headers {"Transfer-Encoding" "chunked"}}
               {:url "https://example.com" :body 1}
               {:url "https://example.com" :timeout-ms 0}
               {:url "https://example.com" :connect-timeout-ms 600001}
               {:url "https://example.com" :max-bytes -1}
               {:url "https://example.com" :max-redirects 21}
               {:url "https://example.com" :allow-http? "yes"}
               {:url "https://example.com" :follow? true}]]
    (is (= :invalid-input (:kind (error-data #(http/request bad)))) (pr-str bad))))

(deftest guard-refuses-plain-http-other-schemes-and-non-public-addresses
  (doseq [[url reason] [["http://example.com/" :scheme] ["ftp://example.com/" :scheme]
                        ["file:///etc/passwd" :scheme] ["example.com" :scheme]
                        ["https://under_score.example/" :url] ["https://exa mple.com/" :url]
                        ["https://localhost/" :address] ["https://127.0.0.1/" :address]
                        ["https://127.1/" :url] ["https://0.0.0.0/" :address]
                        ["https://10.1.2.3/" :address] ["https://172.16.0.1/" :address]
                        ["https://192.168.1.1/" :address] ["https://169.254.169.254/latest" :address]
                        ["https://100.64.0.1/" :address] ["https://224.0.0.1/" :address]
                        ["https://[::1]/" :address] ["https://[::]/" :address]
                        ["https://[fe80::1]/" :address] ["https://[fd12:3456::1]/" :address]
                        ["https://[::ffff:127.0.0.1]/" :address] ["https://[64:ff9b::a00:1]/" :address]]]
    (let [data (error-data #(http/request {:url url}))]
      (is (= [:refused reason url] [(:kind data) (:reason data) (:url data)]) url)))
  (testing "the opt-outs are separate"
    (is (= :scheme (:reason (error-data #(http/request {:url "http://127.0.0.1:1/" :allow-private? true})))))
    (is (= :address (:reason (error-data #(http/request {:url "http://127.0.0.1:1/" :allow-http? true})))))
    (is (= :transport (:kind (error-data #(http/request (merge local {:url "http://127.0.0.1:1/"}))))))))

(deftest public-address-classification
  (let [public? @#'http/public-address?]
    (doseq [address ["8.8.8.8" "1.1.1.1" "172.15.255.255" "172.32.0.1" "100.63.255.255" "100.128.0.1"
                     "169.253.0.1" "192.169.0.1" "198.17.0.1" "198.20.0.1" "223.255.255.255"
                     "2606:4700:4700::1111" "64:ff9b::808:808" "2002:808:808::1"]]
      (is (true? (public? (InetAddress/getByName address))) address))
    (doseq [address ["0.1.2.3" "10.0.0.1" "127.255.255.255" "100.64.0.0" "100.127.255.255" "169.254.0.1"
                     "172.16.0.0" "172.31.255.255" "192.0.0.8" "192.168.0.1" "198.18.0.1" "198.19.255.255"
                     "224.0.0.1" "240.0.0.1" "255.255.255.255" "::" "::1" "::127.0.0.1" "fc00::1" "fdff::1"
                     "fe80::1" "febf::1" "fec0::1" "ff02::1" "64:ff9b::7f00:1" "2002:7f00:1::1" "2002:c0a8:101::1"]]
      (is (false? (public? (InetAddress/getByName address))) address))))

(deftest redirects-are-followed-rechecked-and-limited
  (with-server
    echo
    (fn [other]
      (with-server
        (fn [request]
          (case (:path request)
            "/moved" {:status 301 :headers {"Location" "/echo?from=moved"}}
            "/post" {:status 303 :headers {"location" (str "/echo")}}
            "/keep" {:status 307 :headers {"location" "/echo"}}
            "/away" {:status 302 :headers {"location" (str (:url other) "/echo")}}
            "/loop" {:status 302 :headers {"location" "/loop"}}
            "/private" {:status 302 :headers {"location" (str "http://127.0.0.2:" (:port other) "/")}}
            "/ftp" {:status 302 :headers {"location" "ftp://example.com/"}}
            (echo request)))
        (fn [server]
          (let [r (get! server "/moved")]
            (is (= [200 (str (:url server) "/echo?from=moved") [{:url (str (:url server) "/moved") :status 301}]]
                   [(:status r) (:url r) (:redirects r)])))
          (let [seen #(read-string (:body %))
                post (get! server "/post" :method :post :body "x" :headers {"Content-Type" "text/plain"})
                keep (get! server "/keep" :method :post :body "x" :headers {"Authorization" "Bearer t"})
                away (get! server "/away" :headers {"Authorization" "Bearer t" "Cookie" "c=1" "X-Other" "kept"})]
            (is (= [:get nil nil] [(:method (seen post)) (:body (seen post)) (get-in (seen post) [:headers "content-type"])]))
            (is (= [:post "x" "Bearer t"] [(:method (seen keep)) (:body (seen keep)) (get-in (seen keep) [:headers "authorization"])]))
            (is (= [nil nil "kept"] (map #(get-in (seen away) [:headers %]) ["authorization" "cookie" "x-other"])))
            (is (= (str "127.0.0.1:" (:port other)) (get-in (seen away) [:headers "host"]))))
          (let [r (get! server "/moved" :max-redirects 0)]
            (is (= [301 "/echo?from=moved" []] [(:status r) (get-in r [:headers "location"]) (:redirects r)])))
          (let [data (error-data #(get! server "/loop" :max-redirects 2))]
            (is (= [:too-many-redirects 2 2] [(:kind data) (:max-redirects data) (count (:redirects data))])))
          (is (= [:refused :scheme 1] ((juxt :kind :reason (comp count :redirects)) (error-data #(get! server "/ftp")))))
          (testing "a redirect target meets the same address rule as the first URL"
            (let [only-first (fn [^InetAddress a] (= "127.0.0.1" (.getHostAddress a)))
                  data (with-redefs-fn {#'http/public-address? only-first}
                         #(error-data (fn [] (http/request {:url (str (:url server) "/private") :allow-http? true}))))]
              (is (= [:refused :address "127.0.0.2"] ((juxt :kind :reason :address) data)))
              (is (= [{:url (str (:url server) "/private") :status 302}] (:redirects data))))))))))

(deftest response-bytes-are-capped
  (let [big (apply str (repeat 5000 "a"))
        raw (hk/run-server
              (fn [request]
                (case (:uri request)
                  "/gzip" {:status 200 :headers {"content-encoding" "gzip" "content-type" "text/plain"}
                           :body (ByteArrayInputStream. (gzip big))}
                  "/latin1" {:status 200 :headers {"content-type" "text/plain; charset=ISO-8859-1"}
                             :body (ByteArrayInputStream. (.getBytes "café" "ISO-8859-1"))}
                  "/deflate" {:status 200 :headers {"content-encoding" "deflate"}
                              :body (ByteArrayInputStream. (gzip big))}
                  "/identity" {:status 200 :headers {"content-encoding" "Identity"} :body "plain"}
                  {:status 200 :body big}))
              {:ip "127.0.0.1" :port 0 :legacy-return-value? false})
        url (str "http://127.0.0.1:" (hk/server-port raw))]
    (try
      (let [r (http/request (merge local {:url (str url "/gzip") :max-bytes 100}))]
        (is (= [true 100 (subs big 0 100)] [(:truncated? r) (:bytes r) (:body r)])))
      (let [r (http/request (merge local {:url (str url "/gzip")}))]
        (is (= [false 5000 big] [(:truncated? r) (:bytes r) (:body r)])))
      (is (= "café" (:body (http/request (merge local {:url (str url "/latin1")})))))
      (testing "a content coding other than gzip is refused, not read as text"
        (let [data (error-data #(http/request (merge local {:url (str url "/deflate")
                                                            :headers {"Accept-Encoding" "deflate"}})))]
          (is (= [:transport "deflate"] [(:kind data) (:content-encoding data)])))
        (is (= "plain" (:body (http/request (merge local {:url (str url "/identity")}))))))
      (is (= 5000 (:bytes (http/request (merge local {:url (str url "/plain") :max-bytes 5000})))))
      (let [data (error-data #(http/request (merge local {:url (str url "/plain") :max-bytes 4999})))]
        (is (= [:too-large 4999] [(:kind data) (:max-bytes data)])))
      (finally (hk/server-stop! raw)))))

(deftest timeouts-bound-the-whole-call
  (with-server
    (fn [request] (Thread/sleep (if (= "/slow" (:path request)) 3000 0)) {:status 302 :headers {"location" "/slow"}})
    (fn [server]
      (let [begun (System/nanoTime)
            data (error-data #(get! server "/slow" :timeout-ms 200))
            took (quot (- (System/nanoTime) begun) 1000000)]
        (is (= [:timeout 200] [(:kind data) (:timeout-ms data)]))
        (is (< took 2000) took))
      (let [data (error-data #(get! server "/start" :timeout-ms 200))]
        (is (= [:timeout 1] [(:kind data) (count (:redirects data))]))))))

(deftest timeouts-cover-dns-lookups
  (let [loopback [(InetAddress/getByName "127.0.0.1")]]
    (with-server
      echo
      (fn [server]
        (testing "a slow lookup times out at the deadline"
          (let [begun (System/nanoTime)
                data (with-redefs-fn {#'http/resolve-host (fn [_] (Thread/sleep 2000) loopback)}
                       #(error-data (fn [] (get! server "/" :timeout-ms 100))))
                took (quot (- (System/nanoTime) begun) 1000000)]
            (is (= [:timeout 100] [(:kind data) (:timeout-ms data)]))
            (is (< took 1500) took)))
        (testing "the exchange gets only the time the lookup left"
          (let [budget (promise)]
            (with-redefs-fn {#'http/resolve-host (fn [_] (Thread/sleep 150) loopback)
                             #'http/exchange! (fn [_ _ _ _ _ _ remaining _] (deliver budget remaining) {:status 204})}
              #(get! server "/" :timeout-ms 1000))
            (is (<= 1 (deref budget 0 0) 850))))
        (testing "abandoned lookups keep their slots, so stalled DNS leaves no more threads than slots"
          (let [slots (Semaphore. 2) release (promise) started (atom 0)]
            (with-redefs-fn {#'http/lookups slots
                             #'http/resolve-host (fn [_] (swap! started inc) @release loopback)}
              (fn []
                (dotimes [_ 6]
                  (is (= [:timeout 50] ((juxt :kind :timeout-ms) (error-data #(get! server "/" :timeout-ms 50))))))
                (is (= [2 0] [@started (.availablePermits slots)]))
                (deliver release true)
                (is (= 200 (:status (get! server "/" :timeout-ms 5000))))
                (is (= 3 @started))))
            (is (= 2 (loop [n 0]
                       (if (or (= 2 (.availablePermits slots)) (= n 200))
                         (.availablePermits slots)
                         (do (Thread/sleep 10) (recur (inc n)))))))))))))

(deftest server-bounds-bodies-and-reports-handler-failures
  (let [errors (atom []) called (atom 0)]
    (with-server
      {:max-body-bytes 10 :on-error #(swap! errors conj %)
       :handler (fn [request]
                  (swap! called inc)
                  (case (:path request)
                    "/throw" (throw (ex-info "boom" {:x 1}))
                    "/bad" {:status "ok"}
                    "/nil" nil
                    "/latin1" {:headers {"Content-Type" "text/plain; charset=ISO-8859-1"} :body "café"}
                    {:body (:body request)}))}
      (fn [server]
        (is (= {:host "127.0.0.1" :port (:port server) :url (str "http://127.0.0.1:" (:port server))} server))
        (is (= "0123456789" (:body (get! server "/" :method :post :body "0123456789"))))
        (is (= 1 @called))
        (is (= 413 (:status (get! server "/" :method :post :body "0123456789!"))))
        (is (= 1 @called))
        (is (= [500 500 500] (map #(:status (get! server %)) ["/throw" "/bad" "/nil"])))
        (is (= ["boom" "/throw"] ((juxt (comp :message :error) (comp :path :request)) (first @errors))))
        (is (= {:x 1} (get-in (first @errors) [:error :data])))
        (is (= 3 (count @errors)))
        (let [r (get! server "/latin1")]
          (is (= ["café" 4] ((juxt :body :bytes) r))))))))

(deftest server-sent-events
  (let [done (promise)]
    (with-server
      (fn [request]
        (case (:path request)
          "/events" {:headers {"x-stream" "1"}
                     :sse (fn [emit!]
                            (emit! "one\ntwo")
                            (emit! {:event "update" :id "7" :retry 1000 :data "three"})
                            (emit! {}))}
          "/bad-event" {:sse (fn [emit!] (emit! {:event "a\nb"}))}
          "/forever" {:sse (fn [emit!]
                             (deliver done (loop [n 0]
                                             (if (and (< n 2000) (emit! (str n))) (do (Thread/sleep 5) (recur (inc n))) n))))}))
      (fn [server]
        (let [r (get! server "/events")]
          (is (= 200 (:status r)))
          (is (= ["text/event-stream; charset=utf-8" "no-cache" "1"]
                 (map #(get-in r [:headers %]) ["content-type" "cache-control" "x-stream"])))
          (is (= "data: one\ndata: two\n\nid: 7\nevent: update\nretry: 1000\ndata: three\n\ndata: \n\n" (:body r))))
        (is (= "" (:body (get! server "/bad-event"))))
        (testing "emit! returns false once the client has gone"
          (with-open [socket (Socket. "127.0.0.1" (int (:port server)))]
            (let [out (.getOutputStream socket)]
              (.write out (.getBytes "GET /forever HTTP/1.1\r\nHost: test\r\n\r\n" "UTF-8"))
              (.flush out)
              (is (pos? (.read (.getInputStream socket))))))
          (is (< (deref done 5000 2000) 2000)))))))

(deftest serve-validates-options-and-stop-is-idempotent
  (doseq [bad [nil {} {:handler "x"} {:handler echo :port -1} {:handler echo :port 65536}
               {:handler echo :max-body-bytes 16777217} {:handler echo :host ""}
               {:handler echo :on-error 1} {:handler echo :ip "0.0.0.0"}]]
    (is (= :invalid-input (:kind (error-data #(http/serve! bad)))) (pr-str bad)))
  (is (= :invalid-input (:kind (error-data #(http/stop! {:port 1})))))
  (let [server (http/serve! {:handler echo})]
    (is (true? (http/stop! server)))
    (is (false? (http/stop! server)))
    (is (= :transport (:kind (error-data #(get! server "/")))))))

(deftest html-text-keeps-readable-text
  (is (= "Title This is important, see link. Next paragraph."
         (http/html-text (str "<!DOCTYPE html><html><head><title>Title</title><style>p { color: red }</style>"
                              "<script type=\"text/javascript\">var s = '<p>not text</p>';</script></head>"
                              "<body><p>This is <em>important</em>, see <a href=\"/x\">link</a>.</p>"
                              "<!-- a <p>comment</p> --><div>Next\n\n   paragraph.</div>"
                              "<noscript>Enable JavaScript</noscript><svg><text>chart</text></svg></body></html>"))))
  (is (= "Café & ünïcode “quoted” é 😀 a < b"
         (http/html-text "Caf&eacute; &amp; &uuml;n&iuml;code &ldquo;quoted&rdquo; &#233; &#x1F600; a &lt; b")))
  (is (= "a b c" (http/html-text "a&nbsp;b<br>c")))
  (is (= "&unknown; &#xD800; &#0;" (http/html-text "&unknown; &#xD800; &#0;")))
  (is (= "x < y and y > z" (http/html-text "x < y and y > z")))
  (is (= "before" (http/html-text "before<script>never closed <b>")))
  (testing "a comment opener inside a script, or a script inside a comment, hides nothing after it"
    (is (= "visible" (http/html-text "<script>var x = \"<!--\";</script><p>visible</p>")))
    (is (= "visible" (http/html-text "<!-- <script> -->visible"))))
  (testing "a custom element whose name starts with a hidden one's is text"
    (is (= "visible after" (http/html-text "<script-widget>visible</script-widget><p>after</p>")))
    (is (= "a b c d" (http/html-text "<style-guide>a</style-guide> <noscript-x>b</noscript-x> <template-row>c</template-row> <svg-icon>d</svg-icon>"))))
  (testing "nested template and svg elements hide all their content"
    (is (= "visible" (http/html-text "<template><template>hidden</template>also hidden</template><p>visible</p>")))
    (is (= "a after" (http/html-text "a<SVG><svg viewBox=\"0 0 1 1\">inner</svg>outer</Svg>after")))
    (is (= "after" (http/html-text "<template><svg><text>chart</text></template>after")))
    (is (= "after" (http/html-text "<template><script>\"</template>\"</script><!-- </template> -->hidden</template>after")))
    (is (= "icon after" (http/html-text "<svg/>icon<svg><svg/>hidden</svg>after")))
    (is (= "stray kept" (http/html-text "stray</template>kept"))))
  (is (= "kept" (http/html-text "kept<p class=\"never closed")))
  (is (= "" (http/html-text "")))
  (is (= :invalid-input (:kind (error-data #(http/html-text nil)))))
  (is (str/blank? (http/html-text "<p> </p>"))))

(deftest html-text-is-linear-on-unterminated-tags
  (doseq [html (concat (map #(apply str (repeat 40000 %)) ["<a " "</a " "<p " "<script " "<!x " "<template " "<svg>" "</svg>"])
                       [(apply str (concat (repeat 20000 "<svg>") (repeat 20000 "</template>")))])]
    (let [begun (System/nanoTime)
          text (http/html-text html)
          took (quot (- (System/nanoTime) begun) 1000000)]
      (is (= "" text) (subs html 0 12))
      (is (< took 2000) [(subs html 0 12) took]))))
