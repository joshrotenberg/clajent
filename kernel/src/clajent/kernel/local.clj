(ns clajent.kernel.local
  "Embedded transport: a kernel inside this process, reached without a socket.
   Requests go to the same registry dispatch the RPC server uses, and events
   come from the same subscriptions, so a client cannot tell the difference.
   Loaded only when a client asks for :kernel :local."
  (:require
   [clajent.kernel.core :as core]
   [clajent.kernel.events :as events]
   [clajent.kernel.rpc :as rpc]
   [clajent.kernel.sessions :as sessions]))

(defonce ^:private hook (delay (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable sessions/close-all!))))

(defn ensure-kernel!
  "Start the embedded kernel unless this process already runs one. No socket;
   a journal only if one is given. Its sessions are closed when the process
   exits."
  [{:keys [journal ext] :or {ext '[clajent.kernel.ext.tasks]}}]
  (locking hook
    (when-not (core/running?)
      (core/start! {:port nil :journal journal :ext ext})
      @hook)))

(defn transport [opts]
  (ensure-kernel! opts)
  (let [id [:local (str (random-uuid))]
        sub (atom nil)
        closed? (atom false)
        ctx {:subscribe! (fn [since]
                           (let [s (events/subscribe! id :since since)]
                             (reset! sub s)
                             (select-keys s [:resumed? :seq])))}]
    {:request (fn [op params]
                (try (rpc/invoke op params ctx)
                     (catch Throwable t
                       (let [reply (rpc/error-reply nil t)]
                         (throw (ex-info (get-in reply [:error :message]) reply))))))
     :next-event (fn []
                   (loop []
                     (cond
                       @closed? {:event :disconnected}
                       (nil? @sub) (do (Thread/sleep 50) (recur))
                       :else (or (events/take! @sub 500) (recur)))))
     :close (fn [] (reset! closed? true) (events/unsubscribe! id))
     :label "embedded kernel"}))
