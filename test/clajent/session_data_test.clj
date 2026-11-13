(ns clajent.session-data-test
  (:require [clojure.test :refer [deftest is]]
            [clajent.internal.session-data :as data]))

(def connection-id "019b1e96-6935-7a02-a61e-325504b0b832")
(def conn {:connection-id connection-id :pid 42 :phase :ready :closed? false :alive? true :exit-code nil :close-error nil})
(def opening {:provider :claude :transport :claude-duplex :connection conn})
(def snapshot {:provider :claude :transport :claude-duplex :connection conn
               :identity {:requested-id nil :observed {:status :unknown}}
               :queue {:limit 0 :queued 0} :idle-frames 0 :idle-dropped 0 :idle-requests 0})
(defrecord Facts [provider])
(def cases
  [[data/opening opening true]
   [data/opening (assoc opening :provider :codex :transport :codex-app-server :initialization :completed
                               :thread {:provider :codex :status :created :id connection-id :connection-id connection-id}) true]
   [data/opening (assoc opening :native {"secret" "value"}) false]
   [data/opening (assoc-in opening [:connection :pid] (inc (bigint Long/MAX_VALUE))) false]
   [data/opening (assoc-in opening [:connection :exit-code] false) false]
   [data/opening (->Facts :claude) false]
   [data/snapshot snapshot true]
   [data/snapshot (assoc-in snapshot [:identity :requested-id] (.toUpperCase connection-id)) true]
   [data/snapshot (assoc-in snapshot [:identity :observed]
                           {:status :known :kind :session :id "exact λ" :connection-id connection-id :source :managed-init}) true]
   [data/snapshot (assoc-in snapshot [:identity :observed]
                           {:status :withheld :reason :identity-too-large :observed-length 2048}) true]
   [data/snapshot (assoc-in snapshot [:identity :observed]
                           {:status :withheld :reason :identity-invalid}) true]
   [data/snapshot (assoc-in snapshot [:identity :observed :id] "unknown-status-cannot-carry-an-ID") false]
   [data/snapshot (assoc-in snapshot [:identity :observed :status] :invented) false]
   [data/snapshot (assoc-in snapshot [:identity :requested-id] "not-uuid") false]
   [data/snapshot (update snapshot :identity dissoc :observed) false]
   [data/snapshot (assoc-in snapshot [:connection :closed?] nil) false]
   [data/snapshot (assoc snapshot :queue {:limit 1024 :queued 3}) true]
   [data/snapshot (dissoc snapshot :queue) false]
   [data/snapshot (assoc snapshot :queue {:limit 1025 :queued 0}) false]
   [data/snapshot (assoc snapshot :queue {:limit 2 :queued -1}) false]
   [data/snapshot (assoc-in snapshot [:queue :prompts] ["private"]) false]
   [data/cleanup {:status :closed :connection (assoc conn :phase :closed :closed? true :alive? false :exit-code 0)} true]
   [data/cleanup {:status :incomplete :connection (assoc conn :phase :closed :closed? true)} true]
   [data/cleanup {:status :timeout :connection (assoc conn :phase :closing :closed? true)} true]
   [data/cleanup {:status :not-started} true]
   [data/cleanup {:status :unavailable} true]
   [data/cleanup {:status :failed :error {:kind :transport :reason :cleanup}} true]
   [data/cleanup {:status :failed :error {:kind :rpc :reason :initialize-error :transport :codex-app-server :rpc-code -32600}} true]
   [data/cleanup {:status :closed :connection (assoc conn :phase :closed :closed? true :alive? false :exit-code 0)
                  :codex-home {:status :removed}} true]
   [data/cleanup {:status :closed :connection (assoc conn :phase :closed :closed? true :alive? false :exit-code 0)
                  :codex-home {:status :kept :path "/tmp/clajent-codex-home-1"}} true]
   [data/cleanup {:status :incomplete :connection (assoc conn :phase :closed :closed? true)
                  :codex-home {:status :pending :path "/tmp/clajent-codex-home-1"}} true]
   [data/cleanup {:status :closed :connection (assoc conn :phase :closed :closed? true :alive? false :exit-code 0)
                  :codex-home {:status :kept}} false]
   [data/cleanup {:status :closed :connection (assoc conn :phase :closed :closed? true :alive? false :exit-code 0)
                  :codex-home {:status :removed :path "/tmp/x"}} false]
   [data/cleanup {:status :not-started :codex-home {:status :removed}} false]
   [data/cleanup {:status :closed} false]
   [data/cleanup {:status :not-started :connection conn} false]
   [data/cleanup {:status :failed :error {:kind :transport :reason :cleanup :message "private"}} false]
   [data/cleanup {:status :failed :error {:kind :rpc :reason :initialize-error :rpc-code (inc (bigint Integer/MAX_VALUE))}} false]
   [data/cleanup {:status :invented} false]
   [data/cleanup nil false]])

(def result {:status :completed :provider :claude :transport :claude-duplex
             :identity {:observed {:status :unknown} :native-turn-id {:status :unknown} :local-turn-index 0}
             :answer "exact" :partial-text "partial" :error nil})
#_{:clj-kondo/ignore [:redefined-var]}
(def cases
  (into cases
        [[data/turn-result result true]
         [data/turn-result (assoc result :answer "") true]
         [data/turn-result (assoc result :status :failed :answer nil :error {:kind :provider :reason :turn-failed}) true]
         [data/turn-result (assoc result :status :closed :answer nil) true]
         [data/turn-result (assoc result :status :interrupted :answer nil) true]
         [data/turn-result (assoc result :status :not-started :answer nil :partial-text ""
                                  :error {:kind :cancelled :reason :queue-cancelled}) true]
         [data/turn-result (assoc result :status :not-started :answer nil
                                  :error {:kind :busy :reason :interrupt-pending :transport :claude-duplex}) true]
         [data/turn-result (assoc result :status :not-started) false]
         [data/turn-result {:status :pending :wait-status :expired :provider :codex :transport :codex-app-server} true]
         [data/turn-result (assoc result :status :failed) false]
         [data/turn-result (assoc result :error {:kind :provider :reason :turn-failed}) false]
         [data/turn-result (assoc result :answer nil) false]
         [data/turn-result (assoc result :native {"private" "data"}) false]
         [data/turn-result (assoc-in result [:identity :local-turn-index] -1) false]
         [data/turn-result (assoc-in result [:identity :native-turn-id] {:status :known :id "exact-turn" :source :start-ack}) true]
         [data/turn-result (assoc-in result [:identity :native-turn-id] {:status :withheld :reason :identity-too-large :observed-length 2048}) true]
         [data/turn-result (assoc-in result [:identity :native-turn-id] {:status :known :id (apply str (repeat 1025 "x")) :source :start-ack}) false]
         [data/turn-result {:status :pending :wait-status :expired :provider :claude :transport :claude-duplex :answer "receipt"} false]
         [data/turn-result (map->Facts result) false]]))

(def receipt {:provider :codex :transport :codex-app-server :action :interrupt :status :acknowledged
              :request-id {:status :known :id 3 :source :native-control}
              :identity (:identity result) :error nil})
#_{:clj-kondo/ignore [:redefined-var]}
(def cases
  (into cases [[data/control-receipt receipt true]
               [data/control-receipt (assoc-in receipt [:request-id :id] "literal λ") true]
               [data/control-receipt (assoc-in receipt [:request-id] {:status :unknown}) true]
               [data/control-receipt (assoc-in receipt [:request-id] {:status :withheld :reason :identity-too-large :observed-length 1025}) true]
               [data/control-receipt (assoc receipt :status :failed :error {:kind :provider :reason :interrupt-rejected}) true]
               [data/control-receipt (assoc receipt :status :closed) true]
               [data/control-receipt {:provider :claude :transport :claude-duplex :action :interrupt :status :pending :wait-status :expired} true]
               [data/control-receipt (assoc receipt :status :completed) false]
               [data/control-receipt (assoc receipt :answer "receipt") false]
               [data/control-receipt (assoc-in receipt [:request-id :id] (inc (bigint Long/MAX_VALUE))) false]
               [data/control-receipt (assoc-in receipt [:request-id :id] (apply str (repeat 1025 "x"))) false]
               [data/control-receipt (assoc receipt :error {:kind :provider :reason :interrupt-rejected}) false]]))

(def observation {:provider :claude :transport :claude-duplex :connection-id connection-id
                  :source :managed-side :status :observed
                  :native {:frame {:type :future :native {"literal" [false nil "λ"]}}}})
#_{:clj-kondo/ignore [:redefined-var]}
(def cases
  (into cases [[data/side-observation observation true]
               [data/side-observation (assoc observation :status :empty) false]
               [data/side-observation (-> observation (assoc :status :empty) (dissoc :native)) true]
               [data/side-observation (assoc observation :status :completed) false]
               [data/side-observation (assoc observation :answer "side data") false]
               [data/side-observation (assoc observation :source :full-wire) false]
               [data/side-observation (assoc observation :connection-id "unknown") false]
               [data/side-observation (assoc-in observation [:native :frame] {}) true]
               [data/side-observation (assoc-in observation [:native :frame] {"future" {"text" "\u0000"}}) true]
               [data/side-observation (assoc-in observation [:native :frame] (map->Facts {:provider :claude})) false]
               [data/side-observation (assoc-in observation [:native :frame] {:resource (atom {})}) false]
               [data/side-observation (assoc-in observation [:native :frame] nil) false]
               [data/side-observation (assoc-in observation [:native :extra] "unknown container key") false]
               [data/side-observation (map->Facts observation) false]]))

(def turn-state {:provider :claude :transport :claude-duplex :source :local-native-state :connection conn
                 :phase :running :result-realized? false :text-preview "partial" :event-count 1
                 :identity (:identity result)
                 :callbacks {:kind :claude-permission :observed-count 0 :pending-count 0 :encoding-count 0 :admitted-count 0 :closed? false}
                 :root-queue {:limit 256 :dropped-count 0}
                 :side-queue {:limit 64 :dropped-count 0 :overflow :fail}
                 :error nil})
#_{:clj-kondo/ignore [:redefined-var]}
(def cases
  (into cases (concat
               (for [phase [:queued :not-started :starting :running :settling :closing :completed :failed :interrupted :closed]]
                 [data/turn-snapshot (assoc turn-state :phase phase) true])
               [[data/turn-snapshot (assoc turn-state :phase :completed :result-realized? false) true]
                [data/turn-snapshot (assoc turn-state :result-realized? true) true]
                [data/turn-snapshot (assoc turn-state :phase :ready) false]
                [data/turn-snapshot (assoc turn-state :source :local-queue :phase :queued :queue-position 0) true]
                [data/turn-snapshot (assoc turn-state :phase :queued :queue-position -1) false]
                [data/turn-snapshot (assoc turn-state :source :provider-terminal) false]
                [data/turn-snapshot (assoc turn-state :answer "preview") false]
                [data/turn-snapshot (assoc turn-state :text-preview (apply str (repeat 241 "x"))) false]
                [data/turn-snapshot (assoc turn-state :text-preview "\u0000literal") true]
                [data/turn-snapshot (assoc-in turn-state [:callbacks :pending-count] -1) false]
                [data/turn-snapshot (assoc-in turn-state [:callbacks :request-id] "private") false]
                [data/turn-snapshot (assoc turn-state :event-count (inc (bigint Long/MAX_VALUE))) false]
                [data/turn-snapshot (assoc turn-state :result-realized? nil) false]
                [data/turn-snapshot (map->Facts turn-state) false]
                [data/turn-snapshot (dissoc turn-state :root-queue) false]
                [data/turn-snapshot (assoc-in turn-state [:side-queue :overflow] :block) false]
                [data/turn-snapshot (dissoc turn-state :side-queue) false]
                [data/snapshot (dissoc snapshot :idle-frames) false]
                [data/turn-snapshot (assoc-in turn-state [:root-queue :dropped-count] -1) false]])))

(def permission {:request-id "p1" :tool-name "Read" :input {"file_path" "/λ"}
                 :native {:request {"subtype" "can_use_tool" "tool_name" "Read" "input" {"file_path" "/λ"}}}})
(def approval {:request-id 7 :method "item/commandExecution/requestApproval" :item-id "item" :command nil
               :native {:params {"itemId" "item" "command" nil}}})
(def pending {:provider :claude :transport :claude-duplex :kind :claude-permission :closed? false
              :requests [permission]})
(def callback {:provider :codex :transport :codex-app-server :action :callback-response :status :written
               :request-id {:status :known :id 7 :source :native-control}
               :identity (:identity result) :error nil})
#_{:clj-kondo/ignore [:redefined-var]}
(def cases
  (into cases [[data/pending-callbacks pending true]
               [data/pending-callbacks (assoc pending :requests []) true]
               [data/pending-callbacks (assoc pending :kind :codex-command-approval :requests [approval]) true]
               [data/pending-callbacks (assoc pending :requests [approval]) false]
               [data/pending-callbacks (assoc pending :requests (list permission)) false]
               [data/pending-callbacks (assoc-in pending [:requests 0 :input] (atom {})) false]
               [data/pending-callbacks (assoc-in pending [:requests 0 :grant] true) false]
               [data/pending-callbacks (assoc pending :kind :future) false]
               [data/pending-callbacks (dissoc pending :closed?) false]
               [data/callback-receipt callback true]
               [data/callback-receipt (assoc callback :status :closed :error {:kind :transport :reason :connection-closed}) true]
               [data/callback-receipt {:provider :claude :transport :claude-duplex :action :callback-response
                                       :status :pending :wait-status :expired} true]
               [data/callback-receipt (assoc callback :status :acknowledged) false]
               [data/callback-receipt (assoc callback :action :interrupt) false]
               [data/callback-receipt (assoc callback :error {:kind :transport :reason :connection-closed}) false]
               [data/control-receipt (assoc receipt :action :callback-response) false]
               [data/side-observation (assoc observation :source :managed-root) true]]))

(deftest plain-fact-authorities-retain-data-and-reject-bounded-shape-errors
  (doseq [[spec value valid?] cases]
    (let [problems ((data/checker spec) value)]
      (is (= valid? (nil? problems)))
      (if valid?
        (is (identical? value (data/validate! spec value)))
        (let [e (try (data/validate! spec value) nil (catch clojure.lang.ExceptionInfo e (ex-data e)))]
          (is (= :contract (:kind e)))
          (is (= (first (:problems problems)) (dissoc e :kind)))
          (is (< (count (pr-str e)) 180))
          (is (not (contains? e :value))))))))

(deftest exact-identity-bound-and-opaque-keys-have-no-values-in-diagnostics
  (is (data/identity-text? (apply str (repeat data/identity-limit "λ"))))
  (doseq [value ["" "  " "x\u0000y" (apply str (repeat (inc data/identity-limit) "x")) nil]]
    (is (not (data/identity-text? value))))
  (let [secret (apply str (repeat 10000 "private"))
        e ((data/checker data/snapshot) (assoc snapshot secret secret))]
    (is (= {:problems [{:path [] :reason :unsupported-field}]} e))
    (is (not (.contains (pr-str e) secret))))
  (is (= [:connection :pid]
         (get-in ((data/checker data/snapshot) (assoc-in snapshot [:connection :pid] false)) [:problems 0 :path]))))
