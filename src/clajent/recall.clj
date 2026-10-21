(ns clajent.recall
  "Read-only bounded observations of caller-selected native JSONL archives.
  Historical references never imply a live process or permission to resume it."
  (:require [clajent.internal.toolkit :as t]
            [clajent.internal.strict-json :as json]
            [clojure.data.json :as writer]
            [clojure.java.io :as io] [clojure.string :as str])
  (:import [java.io ByteArrayOutputStream]
           [java.nio ByteBuffer]
           [java.nio.charset StandardCharsets CodingErrorAction]
           [java.nio.file Files LinkOption OpenOption StandardOpenOption]
           [java.nio.file.attribute BasicFileAttributes]))

(defn- absolute! [value key]
  ;; text! rejects NUL before File/Path construction.
  (t/text! value key)
  (let [path (.toPath (io/file value))]
    (when-not (and (.isAbsolute path) (= path (.normalize path))
                   (not (str/includes? value "\u0000")))
      (t/invalid! "Expected a normalized absolute archive path" {:argument key})))
  value)

(defn archive
  "Passive explicit roots: {:roots [{:provider :claude|:codex :path absolute}]};
  each root may name a directory or one archive file. No home discovery or I/O."
  [options]
  (t/options! options #{:roots}) (t/data! options)
  (let [roots (:roots options)]
    (when-not (and (vector? roots) (<= 1 (count roots) 32) (= (count roots) (count (distinct roots))))
      (t/invalid! "Expected 1..32 distinct explicit roots" {:argument :roots}))
    (doseq [root roots]
      (t/options! root #{:provider :path})
      (when-not (#{:claude :codex} (:provider root))
        (t/invalid! "Expected :claude or :codex" {:argument :provider}))
      (absolute! (:path root) :path))
    (doseq [i (range (count roots)) j (range (inc i) (count roots))
            :let [a (nth roots i) b (nth roots j)
                  x (.toPath (io/file (:path a))) y (.toPath (io/file (:path b)))]]
      (when (and (= (:provider a) (:provider b)) (or (.startsWith x y) (.startsWith y x)))
        (t/invalid! "Same-provider archive roots must not overlap" {:argument :roots})))
    {:roots roots}))

(def ^:private defaults
  {:limit 20 :max-entries 2000 :max-files 100 :max-scan-bytes 8388608
   :max-file-bytes 2097152 :max-record-bytes 262144 :max-records 10000
   :max-chars 2000 :include-subagents false})
(defn- options! [options extra]
  (t/options! options (into (conj (set (keys defaults)) :provider) extra))
  (t/data! options)
  (let [result (merge defaults options)]
    (doseq [[key maximum] [[:limit 1000] [:max-entries 100000] [:max-files 10000]
                           [:max-scan-bytes 67108864] [:max-file-bytes 16777216]
                           [:max-record-bytes 16777216] [:max-records 1000000] [:max-chars 65536]]]
      (t/integer! (get result key) 1 maximum key))
    (when-not (or (nil? (:provider result)) (#{:claude :codex} (:provider result)))
      (t/invalid! "Invalid provider filter" {:argument :provider}))
    (when-not (boolean? (:include-subagents result))
      (t/invalid! "include-subagents must be boolean" {}))
    result))
(defn- fold [^String value]
  ;; Context-free Unicode simple case folding: a term must fold identically
  ;; alone and as a substring (whole-string lowercasing breaks final sigma).
  (let [out (StringBuilder.)]
    (loop [offset 0]
      (if (= offset (.length value)) (str out)
        (let [point (.codePointAt value offset)
              folded (Character/toLowerCase (int (Character/toUpperCase (int point))))]
          (.appendCodePoint out (int folded))
          (recur (+ offset (Character/charCount (int point)))))))))
(defn- end-boundary [^String value n]
  (let [end (min n (count value))]
    (if (and (pos? end) (< end (count value)) (Character/isHighSurrogate (.charAt value (dec end)))
             (Character/isLowSurrogate (.charAt value end))) (dec end) end)))
(defn- cut [value n] (when (string? value) (subs value 0 (end-boundary value n))))
(defn- text [value]
  (cond (string? value) value
        (vector? value) (str/join "\n" (keep #(when (map? %) (or (when (string? (get % "text")) (get % "text"))
                                                           (when (string? (get % "content")) (get % "content")))) value))))
(defn- json-text [value] (if (string? value) value (writer/write-str value)))
(defn- block [role b]
  (when (map? b)
    (case (get b "type")
      "text" {:type role :text (get b "text")}
      "thinking" {:type :reasoning :text (get b "thinking")}
      "tool_use" {:type :tool-call :name (get b "name") :text (json-text (get b "input"))}
      "tool_result" {:type :tool-result :text (text (get b "content"))}
      {:type :unknown})))
(defn- project [provider m]
  (if (= provider :claude)
    (if (#{"user" "assistant"} (get m "type"))
      (let [content (get-in m ["message" "content"]) role ({"user" :user "assistant" :assistant} (get m "type"))]
        (cond (string? content) [{:type role :text content}]
              (vector? content) (map #(block role %) content)
              :else [{:type :unknown}]))
      (when-not (#{"summary" "system" "progress" "file-history-snapshot" "queue-operation"
                   "last-prompt" "mode" "custom-title" "agent-name"} (get m "type"))
        [{:type :unknown}]))
    (let [p (get m "payload")]
      (case (get m "type")
        "response_item"
        (case (get p "type")
          "message" (if-let [role ({"user" :user "assistant" :assistant} (get p "role"))]
                      [{:type role :text (text (get p "content"))}] [])
          "reasoning" [{:type :reasoning :text (text (get p "summary"))}]
          ("function_call" "custom_tool_call")
          [{:type :tool-call :name (get p "name") :text (or (get p "arguments") (get p "input"))}]
          ("function_call_output" "custom_tool_call_output")
          [{:type :tool-result :text (json-text (get p "output"))}]
          [{:type :unknown}])
        ("session_meta" "turn_context" "event_msg" "compacted") []
        [{:type :unknown}]))))

(defn- attrs [path]
  (Files/readAttributes path BasicFileAttributes (into-array LinkOption [LinkOption/NOFOLLOW_LINKS])))
(defn- source-path! [{:keys [root path]}]
  ;; Check ordinary symlinked ancestors too, not only the final archive entry.
  ;; These are observations, not protection against a hostile concurrent FS swap.
  (let [base (.toPath (io/file root)) target (.toPath (io/file path))]
    (loop [current base remaining (when-not (= base target) (seq (.relativize base target)))]
      (let [attr (attrs current)]
        (when (or (.isSymbolicLink attr) (and (seq remaining) (not (.isDirectory attr))))
          (throw (ex-info "Archive path contains a non-directory or symlink" {})))
        (when (seq remaining) (recur (.resolve current (str (first remaining))) (next remaining)))))))
(defn- stamp [^BasicFileAttributes attr]
  {:bytes (.size attr) :modified-at (str (.lastModifiedTime attr)) :file-key (some-> (.fileKey attr) str)})
(defn- state [] (atom {:entries 0 :files 0 :bytes 0 :records 0 :complete? true
                       :diagnostics [] :diagnostics-omitted 0 :diagnostic-counts {}}))
(defn- note! [state kind source incomplete?]
  (swap! state (fn [s] (cond-> (update-in s [:diagnostic-counts kind] (fnil inc 0))
                        incomplete? (assoc :complete? false)
                        (< (count (:diagnostics s)) 100) (update :diagnostics conj (assoc source :kind kind))
                        (>= (count (:diagnostics s)) 100) (update :diagnostics-omitted inc)))))
(defn- halt! [state kind source]
  (note! state kind source true)
  (throw (ex-info "Bounded recall scan stopped" {::halt true})))
(defn- discover [config opts state]
  (let [found (atom [])]
    (letfn [(visit [root path depth]
              (when (>= (:entries @state) (:max-entries opts))
                (halt! state :entry-budget {:root (:path root)}))
              (swap! state update :entries inc)
              (let [source {:provider (:provider root) :root (:path root) :path (str path)}]
                (try
                  (let [attr (attrs path)]
                    (cond
                      (.isSymbolicLink attr) (note! state :symlink-skipped source true)
                      (.isDirectory attr)
                      (if (>= depth 64) (note! state :depth-limit source true)
                        (with-open [stream (Files/newDirectoryStream path)]
                          (doseq [child stream] (visit root child (inc depth)))))
                      (.isRegularFile attr)
                      (if (or (str/ends-with? (str path) ".jsonl") (str/ends-with? (str path) ".jsonl.zst"))
                        (do (when (>= (count @found) (:max-files opts)) (halt! state :file-budget source))
                            (swap! found conj source))
                        (when (zero? depth) (note! state :unsupported-root-file source true)))
                      :else (note! state :special-file-skipped source true)))
                  (catch Exception e
                    (if (::halt (ex-data e)) (throw e) (note! state :unreadable-entry source true))))))]
      (try (doseq [root (:roots config) :when (or (nil? (:provider opts)) (= (:provider opts) (:provider root)))]
             (visit root (.toPath (io/file (:path root))) 0))
           (catch clojure.lang.ExceptionInfo e (when-not (::halt (ex-data e)) (throw e)))))
    (sort-by (juxt :provider :path) @found)))

(defn- prefix [path length state]
  (with-open [in (Files/newInputStream path (into-array OpenOption [StandardOpenOption/READ LinkOption/NOFOLLOW_LINKS]))]
    (let [out (ByteArrayOutputStream.) chunk (byte-array (int (min 8192 (max 1 length))))]
      (loop [left length]
        (if (zero? left) (.toByteArray out)
          (let [n (.read in chunk 0 (int (min (alength chunk) left)))]
            (if (= -1 n) (.toByteArray out)
              (do (swap! state update :bytes + n) (.write out chunk 0 n) (recur (- left n))))))))))
(defn- decode [bytes start end]
  (str (.decode (doto (.newDecoder StandardCharsets/UTF_8)
                  (.onMalformedInput CodingErrorAction/REPORT) (.onUnmappableCharacter CodingErrorAction/REPORT))
                (ByteBuffer/wrap bytes start (- end start)))))
(defn- metadata [session m]
  (let [claude? (= :claude (:provider session)) p (if claude? m (get m "payload"))
        meta? (or claude? (= "session_meta" (get m "type")))
        native-id (when meta? (get p (if claude? "sessionId" "id")))
        parent (when (and (not claude?) meta?) (get-in p ["source" "subagent" "thread_spawn" "parent_thread_id"]))
        agent-id (when claude? (get m "agentId"))
        id (if (:subagent? session) (or agent-id (when-not claude? native-id)) native-id)
        observed-parent (cond (string? parent) {:id (cut parent 512) :basis :native}
                              (and claude? (:subagent? session) (string? native-id))
                              {:id (cut native-id 512) :basis :native-session-id})
        timestamp (get m "timestamp")]
    (cond-> session
      (and (string? id) (:id session) (not= id (:id session))) (assoc :identity-conflict? true)
      (and (string? id) (<= 1 (count id) 512) (nil? (:id session))) (assoc :id id :identity-source :native)
      (and meta? (string? (get p "cwd")) (nil? (:cwd session))) (assoc :cwd (cut (get p "cwd") 4096))
      (and (string? timestamp) (nil? (:started-at session))) (assoc :started-at (cut timestamp 128))
      (string? timestamp) (assoc :last-event-at (cut timestamp 128))
      (and observed-parent (nil? (:parent session))) (assoc :parent observed-parent :subagent? true)
      (and observed-parent (:parent session) (not= observed-parent (:parent session)))
      (assoc :lineage-conflict? true))))
(defn- initial-session [source]
  (let [sub? (and (= :claude (:provider source)) (str/includes? (:path source) "/subagents/"))]
    (merge source {:id nil :identity-source nil :cwd nil :title nil :parent nil :subagent? (boolean sub?)})))
(defn- read-file [source opts state]
  (let [path (.toPath (io/file (:path source))) session (atom (initial-session source)) items (atom [])]
    (swap! state update :files inc)
    (if (str/ends-with? (:path source) ".zst")
      (note! state :compressed-unsupported source true)
      (try
        (let [_ (source-path! source) before (attrs path)
              _ (when-not (.isRegularFile before) (throw (ex-info "Archive ceased being regular" {})))
              available (- (:max-scan-bytes opts) (:bytes @state))
              length (min (.size before) (:max-file-bytes opts) available)
              bytes (prefix path length state) n (alength bytes)
              clipped? (< n (.size before))
              _ (swap! session assoc :observation {:before (stamp before)})]
          (when clipped?
            (note! state (cond (< n length) :short-read
                              (= length available) :scan-byte-budget :else :file-byte-budget) source true))
          (loop [start 0 end 0 line 1]
            (when (< start n)
              (when (>= (:records @state) (:max-records opts)) (halt! state :record-budget source))
              (if (and (< end n) (not= 10 (bit-and 255 (aget ^bytes bytes end))))
                (recur start (inc end) line)
                (let [terminated? (< end n) location (assoc source :line line)]
                  (swap! state update :records inc)
                  (cond
                    (and (not terminated?) clipped?) (note! state :clipped-record location true)
                    (> (- end start) (:max-record-bytes opts)) (note! state :record-byte-budget location true)
                    :else
                    (try
                      (let [raw (decode bytes start end) m (json/read-document raw)]
                        (if-not (map? m) (note! state :non-object-record location true)
                          (do
                            (let [previous @session updated (swap! session metadata m)]
                              (when (and (:identity-conflict? updated) (not (:identity-conflict? previous)))
                                (note! state :identity-conflict location true))
                              (when (and (:lineage-conflict? updated) (not (:lineage-conflict? previous)))
                                (note! state :lineage-conflict location true)))
                            (let [projected (vec (take 129 (project (:provider source) m)))]
                              (when (> (count projected) 128) (note! state :item-budget location true))
                              (doseq [[index item] (map-indexed vector (take 128 projected))]
                                (if (or (nil? item) (= :unknown (:type item)))
                                  (note! state :unknown-record location false)
                                  (if-not (or (string? (:text item)) (string? (:name item)))
                                    (note! state :unsupported-content location true)
                                    (let [_ (when (or (and (some? (:text item)) (not (string? (:text item))))
                                                       (and (some? (:name item)) (not (string? (:name item)))))
                                              (note! state :unsupported-content location true))
                                          item (-> item
                                                   (update :text #(when (string? %) %))
                                                   (update :name #(cut % 512))
                                                   (assoc :source (assoc location :item index)
                                                          :timestamp (cut (get m "timestamp") 128)))]
                                      (when (and (= :user (:type item)) (nil? (:title @session)) (string? (:text item)))
                                        (swap! session assoc :title (cut (:text item) 200)))
                                      (swap! items conj item)))))))))
                      (catch Exception _ (note! state (if terminated? :malformed-record :truncated-record) location true))))
                  (when (and (not terminated?) (not clipped?)) (note! state :unterminated-tail location true))
                  (recur (inc end) (inc end) (inc line))))))
          (let [after (stamp (attrs path))]
            (swap! session assoc-in [:observation :after] after)
            (when-not (= (stamp before) after) (note! state :archive-changed source true))))
        (catch Exception e
          (if (::halt (ex-data e)) nil (note! state :unreadable-file source true)))))
    {:session @session :items @items}))
(defn- collect [config opts state]
  (let [sources (discover config opts state)]
    (loop [left sources out []]
      (if (empty? left) out
        (if (or (>= (:bytes @state) (:max-scan-bytes opts)) (>= (:records @state) (:max-records opts)))
          (do (note! state :scan-budget (first left) true) out)
          (recur (rest left) (conj out (read-file (first left) opts state))))))))
(defn- visible? [opts session] (or (:include-subagents opts) (not (:subagent? session))))
(defn- receipt [state items limit]
  (let [s @state]
    (assoc (select-keys s [:complete? :diagnostics :diagnostics-omitted :diagnostic-counts])
           :scanned (select-keys s [:entries :files :bytes :records])
           :items (vec (take limit items)) :more-results? (> (count items) limit))))
(defn- reference! [config reference]
  (t/options! reference #{:provider :id :root :path}) (t/data! reference)
  (when-not (#{:claude :codex} (:provider reference)) (t/invalid! "Invalid reference provider" {}))
  (absolute! (:root reference) :root) (absolute! (:path reference) :path)
  (when-some [id (:id reference)] (t/text! id :id))
  (let [root {:provider (:provider reference) :path (:root reference)}
        root-path (.toPath (io/file (:root reference))) path (.toPath (io/file (:path reference)))]
    (when-not (and (some #{root} (:roots config)) (.startsWith path root-path)
                   (or (str/ends-with? (:path reference) ".jsonl") (str/ends-with? (:path reference) ".jsonl.zst")))
      (t/invalid! "Reference must belong to an explicitly selected root" {})))
  reference)
(defn session-ref
  "Select the exact historical provider/root/path/id observation; no resume."
  [session] (select-keys session [:provider :id :root :path]))

(defn sessions
  "List observed sessions in provider/path order. Every scan has explicit/default
  entry/file/source-byte/record budgets; inspect diagnostics and complete?."
  ([config] (sessions config {}))
  ([config options]
   (let [config (archive config) opts (options! options #{}) state (state)
         records (collect config opts state)]
     (receipt state (mapv :session (filter #(visible? opts (:session %)) records)) (:limit opts)))))

(defn find-session
  "Exact provider/id lookup. State is found, ambiguous, not-found or inconclusive;
  a bounded/partial scan never establishes uniqueness or absence. No ID prefixes."
  ([config identity] (find-session config identity {}))
  ([config identity options]
   (t/options! identity #{:provider :id}) (t/text! (:id identity) :id)
   (when-not (#{:claude :codex} (:provider identity)) (t/invalid! "Invalid identity provider" {}))
   (let [config (archive config) opts (options! options #{}) state (state)
         _ (when-not (some #(= (:provider identity) (:provider %)) (:roots config))
             (t/invalid! "Exact lookup requires a selected root for its provider" {:argument :provider}))
         _ (when (and (:provider opts) (not= (:provider identity) (:provider opts)))
             (t/invalid! "Conflicting provider filter" {}))
         records (collect config (assoc opts :provider (:provider identity)) state)
         matches (filterv #(= (:id identity) (get-in % [:session :id])) records)
         result (receipt state (mapv :session matches) (:limit opts))]
     (assoc result :state (cond (> (count matches) 1) :ambiguous
                                (or (not (:complete? result)) (some #(nil? (get-in % [:session :id])) records)) :inconclusive
                                (= 1 (count matches)) :found :else :not-found)))))

(defn transcript
  "Read one exact reference, with item offset/limit. Offsets count projected items
  in this fresh observation, not a stable archive cursor; source lines are 1-based."
  ([config reference] (transcript config reference {}))
  ([config reference options]
   (let [config (archive config) reference (reference! config reference) opts (options! options #{:offset})
         offset (get opts :offset 0) _ (t/integer! offset 0 1000000 :offset)
         _ (when (and (:provider opts) (not= (:provider opts) (:provider reference)))
             (t/invalid! "Conflicting provider filter" {}))
         state (state) {:keys [session items]} (read-file (dissoc reference :id) opts state)
         mismatch? (and (:id reference) (not= (:id reference) (:id session)))
         _ (when mismatch? (note! state :identity-mismatch (dissoc reference :id) true))
         visible (if mismatch? [] (drop offset items))
         trimmed (mapv #(assoc % :text (cut (:text %) (:max-chars opts))
                                 :text-truncated? (> (count (:text %)) (:max-chars opts))) visible)
         result (receipt state trimmed (:limit opts))]
     (assoc result :session session
                   :next-offset (when (:more-results? result) (+ offset (count (:items result))))))))

(defn query-terms
  "Literal case-insensitive words and quoted phrases; no regex or shell syntax."
  [query]
  (t/text! query :query)
  (when (> (count query) 4096) (t/invalid! "Query exceeds 4096 characters" {}))
  (vec (keep (fn [[_ phrase word]] (let [s (or phrase word)] (when-not (str/blank? s) (fold s))))
             (re-seq #"\"([^\"]+)\"|([^\s\"]+)" query))))
(defn- original-index [^String original ^String folded index]
  ;; Keep source-coordinate mapping if a simple fold changes UTF-16 width.
  (if (= (count original) (count folded)) index
    (loop [lo 0 hi (count original)]
      (if (= lo hi) lo
        (let [mid (quot (+ lo hi 1) 2)]
          (if (<= (count (fold (.substring original 0 mid))) index)
            (recur mid hi) (recur lo (dec mid))))))))
(defn search
  "Find projected items containing all literal terms in the same text item.
  Flat hits carry exact session refs and line/item provenance. No rg dependency."
  ([config query] (search config query {}))
  ([config query options]
   (let [config (archive config) opts (options! options #{}) terms (query-terms query)
         _ (when (empty? terms) (t/invalid! "Expected at least one query term" {}))
         state (state) records (collect config opts state)
         hits (for [{:keys [session items]} records :when (visible? opts session)
                    item items :let [folded (when (string? (:text item)) (fold (:text item)))]
                    :when (and folded (every? #(str/includes? folded %) terms))]
                (let [s (:text item) at (original-index s folded (str/index-of folded (first terms)))
                      before (min 80 (max 0 (- (:max-chars opts) (count (first terms)))))
                      start (end-boundary s (max 0 (- at before))) end (end-boundary s (+ start (:max-chars opts)))]
                  (assoc (select-keys item [:type :name :timestamp :source])
                         :session (session-ref session) :text (subs s start end)
                         :text-truncated? (or (pos? start) (< end (count s))))))]
     (receipt state (vec hits) (:limit opts)))))
