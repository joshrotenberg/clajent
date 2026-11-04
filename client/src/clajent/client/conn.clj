(ns clajent.client.conn
  "Client for the session RPC server.

   A reader thread routes replies to the promise of the matching request id
   and queues pushed events, so one connection carries both."
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.pprint :as pp]
   [clajent.protocol.wire :as wire])
  (:import
   (java.net InetSocketAddress Socket)
   (java.util.concurrent LinkedBlockingQueue)))

(defn connect
  "Open a connection. Throws if nothing is listening."
  [& {:keys [host port codec] :or {host "127.0.0.1" port 7979 codec :edn}}]
  (let [sock (doto (Socket.) (.connect (InetSocketAddress. ^String host (int port)) 1000))
        conn {:socket sock
              :host host :port port :codec codec
              :writer (io/writer (.getOutputStream sock))
              :lock (Object.)
              :next-id (atom 0)
              :pending (atom {})
              :events (LinkedBlockingQueue.)}
        r (io/reader (.getInputStream sock))]
    (future
      (try
        (loop []
          (when-let [[_ msg] (wire/read-msg r)]
            (if-let [p (get @(:pending conn) (:id msg))]
              (do (swap! (:pending conn) dissoc (:id msg)) (deliver p msg))
              (.put ^LinkedBlockingQueue (:events conn) msg))
            (recur)))
        (catch Exception _ nil)
        (finally
          (.put ^LinkedBlockingQueue (:events conn) {:event :disconnected}))))
    conn))

(defn close [conn] (.close ^Socket (:socket conn)))

(defn reply-timeout
  "How long to wait for a reply: 10s, plus the op's own :timeout-ms when it
   has one (an op like :task/wait answers only after waiting that long)."
  [params]
  (+ 10000 (let [t (:timeout-ms params)] (if (pos-int? t) t 0))))

(defn request
  "Send a request and wait for its reply. Returns the result or throws."
  [conn op & [params]]
  (let [id (swap! (:next-id conn) inc)
        p (promise)]
    (swap! (:pending conn) assoc id p)
    (wire/write-msg! (:writer conn) (:lock conn) (:codec conn) {:id id :op op :params params})
    (let [reply (deref p (reply-timeout params) ::timeout)]
      (cond
        (= ::timeout reply) (do (swap! (:pending conn) dissoc id)
                                (throw (ex-info (str "timeout waiting for " op) {:op op :code :timeout})))
        (:error reply) (throw (ex-info (get-in reply [:error :message]) reply))
        :else (:result reply)))))

(defn next-event
  "Block until the server pushes an event."
  [conn]
  (.take ^LinkedBlockingQueue (:events conn)))

(defn -main
  "bb call <op> [params-edn] [--transit] [--port N]"
  [& args]
  ;; parsed by hand: babashka.cli reads a leading `:op` as an option name
  (let [[[op params] opts] (loop [as args pos [] opts {}]
                             (case (first as)
                               nil [pos opts]
                               "--port" (recur (nnext as) pos (assoc opts :port (parse-long (second as))))
                               "--transit" (recur (next as) pos (assoc opts :transit true))
                               (recur (next as) (conj pos (first as)) opts)))
        conn (connect :port (or (:port opts) 7979) :codec (if (:transit opts) :transit :edn))]
    (pp/pprint (request conn (keyword (subs op (if (= \: (first op)) 1 0)))
                        (some-> params edn/read-string)))
    (close conn)
    (shutdown-agents)))
