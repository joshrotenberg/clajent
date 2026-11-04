(ns clajent.kernel.rpc
  "RPC over a loopback socket, one message per line, EDN or transit+json
   (clajent.protocol.wire). Every op is a :command in the registry; this namespace only
   frames, validates, dispatches and streams.

   Errors are {:id :error {:code kw :message str ...}}. Codes: :parse-error,
   :unknown-op, :invalid-params, :not-found, :not-live, :busy, :vetoed,
   :invalid-state, :unsupported, and :failed for anything else. A turn that
   fails is not an RPC error; it is a :session/turn-completed event.

   :events/subscribe {:since N} streams events to the connection: the events
   after N if they are still buffered, else a :kernel/snapshot (marked :lost
   when N was given)."
  (:require
   [clojure.java.io :as io]
   [clojure.set :as set]
   [clojure.string :as str]
   [clajent.kernel.events :as events]
   [clajent.kernel.registry :as registry]
   [clajent.protocol.wire :as wire])
  (:import
   (java.io BufferedReader)
   (java.net InetAddress ServerSocket Socket)))

(defn- invalid! [msg data] (throw (ex-info msg (assoc data :code :invalid-params))))

(defn check-params!
  "Params must be a map whose keys the op declares, with its :required keys."
  [op {:keys [params required]} p]
  (when-not (or (nil? p) (map? p))
    (invalid! (str op " takes a map of params") {:op op}))
  (let [allowed (set (concat params required))
        unknown (set/difference (set (keys p)) allowed)
        missing (remove #(some? (get p %)) required)]
    (when (seq unknown)
      (invalid! (str op " does not take " (str/join ", " (map pr-str (sort-by str unknown)))
                     (if (seq allowed) (str "; it takes " (str/join ", " (map pr-str (concat required params)))) "; it takes no params"))
                {:op op :unknown (vec unknown)}))
    (when (seq missing)
      (invalid! (str op " needs " (str/join ", " (map pr-str missing))) {:op op :missing (vec missing)}))))

(defn invoke
  "Validate and run one op through the registry."
  [op params ctx]
  (let [{:keys [kind handler] :as spec} (registry/lookup op)]
    (when-not (= :command kind)
      (throw (ex-info (str "unknown op " (pr-str op)) {:code :unknown-op :op op})))
    (check-params! op spec params)
    (handler (or params {}) ctx)))

(defn error-reply [id ^Throwable t]
  (let [data (ex-data t)]
    {:id id
     :error (merge {:code (or (:code data) :failed) :message (or (ex-message t) (str (type t)))}
                   (select-keys data [:op :unknown :missing :veto :session/id :turn/id :request-id]))}))

(defn- stream! [send! closed? sub-id sub]
  (future
    (try
      (while (not @closed?)
        (when-let [e (events/take! sub 250)]
          (send! e)))
      (finally (events/unsubscribe! sub-id)))))

(defn- serve-conn [^Socket sock]
  (let [^BufferedReader r (io/reader (.getInputStream sock))
        w (io/writer (.getOutputStream sock))
        lock (Object.)
        codec (atom :edn)
        closed? (atom false)
        sub-id [:conn (str (random-uuid))]
        send! (fn [msg]
                (try (wire/write-msg! w lock @codec msg)
                     (catch Exception _ (reset! closed? true))))
        ctx {:subscribe! (fn [since]
                           (let [sub (events/subscribe! sub-id :since since)]
                             (stream! send! closed? sub-id sub)
                             (select-keys sub [:resumed? :seq])))}]
    (try
      (loop []
        (when-let [line (.readLine r)]
          (let [c (wire/detect line)
                req (try ((get-in wire/codecs [c :decode]) line) (catch Exception e e))]
            (reset! codec c)
            (if (or (instance? Throwable req) (not (map? req)))
              ;; a bad line gets an error and leaves the connection usable
              (send! {:id nil :error {:code :parse-error
                                      :message (if (instance? Throwable req) (ex-message req) "a request must be a map")}})
              (let [{:keys [id op params]} req]
                ;; each request on its own thread: a slow op never holds up the next one
                (future
                  (send! (try {:id id :result (invoke op params ctx)}
                              (catch Throwable t (error-reply id t))))))))
          (recur)))
      (catch Exception _ nil)
      (finally
        (reset! closed? true)
        (events/unsubscribe! sub-id)
        (.close sock)))))

(defn start!
  "Listen on 127.0.0.1:port. Returns the ServerSocket."
  [port]
  (let [ss (ServerSocket. (int port) 50 (InetAddress/getLoopbackAddress))]
    (future
      (while (not (.isClosed ss))
        (try (let [sock (.accept ss)] (future (serve-conn sock)))
             (catch Exception _ nil))))
    ss))
