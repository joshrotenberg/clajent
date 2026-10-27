(ns clajent.skills
  "Explicit namespace guidance as bounded data. Never loads or invokes an API."
  (:refer-clojure :exclude [read-file select])
  (:require [clajent.internal.toolkit :as t] [clojure.edn :as edn]
            [clojure.java.io :as io] [clojure.string :as str] [clojure.set :as set])
  (:import [java.io ByteArrayOutputStream PushbackReader StringReader]
           [java.nio ByteBuffer] [java.nio.charset StandardCharsets CodingErrorAction]
           [java.nio.file Files LinkOption OpenOption]
           [java.nio.file.attribute BasicFileAttributes] [java.security MessageDigest]))

(defn- fail! [kind message data] (throw (ex-info message (assoc data :kind kind))))
(defn- check! [ok reason path]
  (when-not ok (fail! :invalid-skill "Invalid namespace skill" {:reason reason :path path})))
(defn- namespace-symbol? [x]
  (and (symbol? x) (nil? (namespace x))
       (<= (count (str x)) 256)
       (boolean (re-matches #"[A-Za-z_][A-Za-z0-9_-]*(\.[A-Za-z_][A-Za-z0-9_-]*)*" (str x)))))
(defn- api-symbol? [x]
  (and (symbol? x) (some? (namespace x))
       (namespace-symbol? (symbol (namespace x)))
       (not (str/blank? (name x))) (<= (count (name x)) 256)))
(defn- text? [x] (and (string? x) (not (str/blank? x)) (not (str/includes? x "\u0000"))))
(defn- bounded-data! [value]
  (loop [todo [[value 1]] nodes 0 chars 0]
    (when (seq todo)
      (let [[x depth] (peek todo) more (pop todo)
            string-like? (or (string? x) (symbol? x) (keyword? x))
            n (if string-like? (count (str x)) 0) chars (+ chars n)]
        (check! (< nodes 10000) :node-limit [])
        (check! (<= depth 32) :depth-limit [])
        (check! (<= chars 262144) :character-limit [])
        (check! (and (nil? (meta x)) (not (record? x))) :runtime-or-metadata [])
        (when (string? x)
          (check! (and (<= n 8192) (.canEncode (.newEncoder StandardCharsets/UTF_8) ^String x)) :invalid-text []))
        (if (coll? x)
          (do
            (check! (or (map? x) (vector? x) (list? x) (set? x)) :runtime-object [])
            (check! (<= (count x) 128) :collection-limit [])
            (recur (into more (map #(vector % (inc depth)) (if (map? x) (mapcat identity x) x))) (inc nodes) chars))
          (do (check! (or (nil? x) (boolean? x) (number? x) string-like?) :runtime-object [])
              (recur more (inc nodes) chars)))))))
(defn- fields! [m required optional path]
  (check! (and (map? m) (not (record? m))) :expected-map path)
  (check! (set/subset? required (set (keys m))) :missing-fields path)
  (check! (set/subset? (set (keys m)) (set/union required optional)) :unknown-fields path))
(defn- texts! [xs path]
  (check! (and (vector? xs) (every? text? xs)) :expected-text-vector path))
(defn- examples! [xs path]
  (check! (vector? xs) :expected-examples path)
  (doseq [[i example] (map-indexed vector xs)]
    (let [p (conj path i)]
      (fields! example #{:path} #{:var :section :phase :requires-local-retained-evidence :runnable-standalone?} p)
      (check! (text? (:path example)) :example-path p)
      (when (contains? example :var) (check! (api-symbol? (:var example)) :example-var p))
      (when (contains? example :section) (check! (text? (:section example)) :example-section p))
      (when (contains? example :phase) (check! (keyword? (:phase example)) :example-phase p))
      (doseq [k [:requires-local-retained-evidence :runnable-standalone?] :when (contains? example k)]
        (check! (boolean? (get example k)) :example-flag (conj p k))))))
(defn- validation-options! [options]
  (t/options! options #{:api-index :legacy-operations? :expected-namespace})
  (when (contains? options :legacy-operations?)
    (when-not (boolean? (:legacy-operations? options)) (t/invalid! "legacy-operations? must be boolean" {})))
  (when (contains? options :expected-namespace)
    (when-not (namespace-symbol? (:expected-namespace options)) (t/invalid! "Invalid expected namespace" {})))
  (when (contains? options :api-index)
    (when-not (and (set? (:api-index options)) (<= (count (:api-index options)) 4096)
                   (every? api-symbol? (:api-index options)))
      (t/invalid! "API index must be an explicit bounded set of qualified symbols" {})))
  options)
(defn- definition! [d options]
  (bounded-data! d)
  (fields! d #{:format :id :version :namespace :summary :operations :provenance}
           #{:when :related :pitfalls :examples} [])
  (check! (= :clajent.skill/v1 (:format d)) :unsupported-format [:format])
  (check! (namespace-symbol? (:namespace d)) :namespace [:namespace])
  (when-let [expected (:expected-namespace options)]
    (check! (= expected (:namespace d)) :namespace-mismatch [:namespace]))
  (check! (and (keyword? (:id d)) (= (str (:namespace d)) (namespace (:id d)))) :identity [:id])
  (check! (and (integer? (:version d)) (<= 1 (:version d) Long/MAX_VALUE)) :version [:version])
  (check! (text? (:summary d)) :summary [:summary])
  (doseq [k [:when :pitfalls] :when (contains? d k)] (texts! (get d k) [k]))
  (when (contains? d :related)
    (check! (and (vector? (:related d)) (every? namespace-symbol? (:related d))) :related [:related]))
  (when (contains? d :examples) (examples! (:examples d) [:examples]))
  (let [p (:provenance d)]
    (fields! p #{:status :library-revision :sources}
             #{:library-base :target-revision :source-sha256 :observed-usage-attempts
               :verified-attempts :guidance-verification} [:provenance])
    (check! (#{:proposed :observed :reviewed :caller-reviewed} (:status p)) :provenance-status [:provenance :status])
    (doseq [k [:library-revision :library-base :target-revision] :when (contains? p k)]
      (check! (or (and (= k :library-revision) (nil? (get p k))) (text? (get p k))) :provenance-revision [:provenance k]))
    (doseq [k [:sources :observed-usage-attempts :verified-attempts] :when (contains? p k)]
      (texts! (get p k) [:provenance k]))
    (when (contains? p :guidance-verification)
      (check! (keyword? (:guidance-verification p)) :guidance-verification [:provenance :guidance-verification]))
    (when (contains? p :source-sha256)
      (check! (and (map? (:source-sha256 p))
                   (every? (fn [[path sha]] (and (text? path) (string? sha) (re-matches #"[0-9a-f]{64}" sha)))
                           (:source-sha256 p))) :source-hashes [:provenance :source-sha256])))
  (check! (and (map? (:operations d)) (seq (:operations d))) :operations [:operations])
  (let [normalized (mapv (fn [[op facts]]
                           (let [op (if (and (:legacy-operations? options) (keyword? op)) (symbol (namespace op) (name op)) op)]
                             (check! (and (api-symbol? op) (= (str (:namespace d)) (namespace op))) :operation-symbol [:operations])
                             (fields! facts #{:purpose :arguments :returns :invariants} #{:examples} [:operations op])
                             (check! (text? (:purpose facts)) :purpose [:operations op])
                             (check! (text? (:returns facts)) :returns [:operations op])
                             (texts! (:arguments facts) [:operations op :arguments])
                             (texts! (:invariants facts) [:operations op :invariants])
                             (when (contains? facts :examples) (examples! (:examples facts) [:operations op :examples]))
                             [op facts])) (:operations d))]
    (check! (= (count normalized) (count (set (map first normalized)))) :ambiguous-operations [:operations])
    (assoc d :version (long (:version d)) :operations (into (sorted-map-by #(compare (str %1) (str %2))) normalized))))

(declare parse encode)
(defn validate
  "Pure v1 schema/API-index report. Legacy keyword conversion is explicit and
  warning-bearing. Neither provenance status nor validation endorses guidance."
  ([definition] (validate definition {}))
  ([definition options]
   (validation-options! options)
   (try
     (let [d (definition! definition options)
           _ (check! (= d (parse (.getBytes ^String (encode d) StandardCharsets/UTF_8))) :not-roundtrippable [])
           examples (concat (:examples d) (mapcat :examples (vals (:operations d))))
           refs (concat (keys (:operations d)) (keep :var examples))
           missing (when (contains? options :api-index)
                     (sort-by str (remove (:api-index options) (set refs))))
           errors (mapv #(hash-map :kind :missing-api-reference :severity :error :reference %) missing)
           warnings (cond-> []
                      (some keyword? (keys (:operations definition))) (conj {:kind :legacy-operation-keywords :severity :warning})
                      (nil? (get-in d [:provenance :library-revision])) (conj {:kind :unrecorded-library-revision :severity :warning}))]
       {:valid? (empty? errors) :definition (when (empty? errors) d) :diagnostics (into (vec warnings) errors)})
     (catch clojure.lang.ExceptionInfo error
       {:valid? false :definition nil :diagnostics [(assoc (ex-data error) :severity :error)]}))))
(defn- valid! [definition options]
  (let [r (validate definition options)]
    (when-not (:valid? r) (fail! :invalid-skill "Invalid namespace skill" {:diagnostics (:diagnostics r)}))
    r))
(defn- canonical [x]
  (cond (map? x) (into (sorted-map-by #(compare (pr-str %1) (pr-str %2))) (map (fn [[k v]] [k (canonical v)]) x))
        (vector? x) (mapv canonical x) :else x))
(defn- encode [x]
  (binding [*print-length* nil *print-level* nil *print-meta* false *print-dup* false *print-readably* true *print-namespace-maps* false]
    (pr-str (canonical x))))
(defn- byte-sha [bytes]
  (apply str (map #(format "%02x" (bit-and 255 %)) (.digest (MessageDigest/getInstance "SHA-256") ^bytes bytes))))
(defn- text-sha [text] (byte-sha (.getBytes ^String text StandardCharsets/UTF_8)))
(defn- absolute! [value]
  (t/text! value :path)
  (let [p (.toPath (io/file value))]
    (when-not (and (.isAbsolute p) (= value (str (.normalize p))))
      (t/invalid! "Expected a normalized absolute path" {})) p))
(defn- checked-path! [path]
  (loop [current (.getRoot path) parts (seq path)]
    (when (Files/isSymbolicLink current) (fail! :unsafe-skill-path "Symlinked skill path" {}))
    (when (seq parts) (recur (.resolve current (str (first parts))) (next parts)))))
(defn- attrs [path] (Files/readAttributes path BasicFileAttributes (into-array LinkOption [LinkOption/NOFOLLOW_LINKS])))
(defn- stamp [^BasicFileAttributes a] [(.size a) (.lastModifiedTime a) (.fileKey a)])
(defn- file-bytes [path limit]
  (with-open [input (Files/newInputStream path (into-array OpenOption [LinkOption/NOFOLLOW_LINKS]))]
    (let [out (ByteArrayOutputStream.) buffer (byte-array 8192)]
      (loop [total 0]
        (let [n (.read input buffer 0 (int (min 8192 (inc (- limit total)))))]
          (cond (neg? n) (.toByteArray out)
                (> (+ total n) limit) (fail! :skill-too-large "Skill exceeds byte limit" {:max-bytes limit :bytes-seen (inc limit)})
                :else (do (.write out buffer 0 n) (recur (+ total n)))))))))
(def ^:private namespace-map-chars
  "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_.-")
(defn- namespace-map-brace [^String text start]
  (let [n (count text)
        start (loop [i start comment? false]
                (if (< i n)
                  (let [c (.charAt text i)]
                    (cond comment? (recur (inc i) (not (#{\newline \return} c)))
                          (or (= c \,) (Character/isWhitespace c)) (recur (inc i) false)
                          (= c \;) (recur (inc i) true)
                          :else i)) i))
        token-end (loop [i start]
                    (if (and (< i n) (<= (- i start) 256) (str/index-of namespace-map-chars (.charAt text i)))
                      (recur (inc i)) i))
        brace (loop [i token-end]
                (if (and (< i n) (or (= \, (.charAt text i)) (Character/isWhitespace (.charAt text i)))) (recur (inc i)) i))]
    (when (and (namespace-symbol? (symbol (subs text start token-end)))
               (< brace n) (= \{ (.charAt text brace)))
      brace)))
(defn- preflight! [^String text]
  (loop [offset 0 stack [] string? false escape? false comment? false]
    (if (= offset (count text))
      (when (or string? (seq stack)) (fail! :invalid-skill-edn "Unterminated skill EDN" {}))
      (let [c (.charAt text offset)
            nxt (when (< (inc offset) (count text)) (.charAt text (inc offset)))]
        (cond
          comment? (recur (inc offset) stack false false (not (or (= c \newline) (= c \return))))
          escape? (recur (inc offset) stack true false false)
          string? (recur (inc offset) stack (not= c \") (= c \\) false)
          (= c \;) (recur (inc offset) stack false false true)
          (= c \") (recur (inc offset) stack true false false)
          (or (= c \^) (= c \\) (and (= c \#) (not (#{\{ \:} nxt))))
          (fail! :unsupported-skill-edn "Unsupported skill EDN reader syntax" {})
          (and (= c \#) (= nxt \:))
          (if-let [brace (namespace-map-brace text (+ offset 2))]
            (do (when (>= (count stack) 32) (fail! :skill-depth-limit "Skill EDN nesting limit" {}))
                (recur (inc brace) (conj stack \{) false false false))
            (fail! :unsupported-skill-edn "Unsupported skill EDN reader syntax" {}))
          (#{\[ \{ \(} c)
          (do (when (>= (count stack) 32) (fail! :skill-depth-limit "Skill EDN nesting limit" {}))
              (recur (inc offset) (conj stack c) false false false))
          (#{\] \} \)} c)
          (do (when-not (= (peek stack) ({\] \[ \} \{ \) \(} c)) (fail! :invalid-skill-edn "Unbalanced skill EDN" {}))
              (recur (inc offset) (pop stack) false false false))
          :else (recur (inc offset) stack false false false))))))
(defn- parse [bytes]
  (let [text (try (str (.decode (doto (.newDecoder StandardCharsets/UTF_8)
                                     (.onMalformedInput CodingErrorAction/REPORT)
                                     (.onUnmappableCharacter CodingErrorAction/REPORT)) (ByteBuffer/wrap bytes)))
                  (catch java.nio.charset.CharacterCodingException e
                    (fail! :invalid-skill-encoding "Skill must be strict UTF8" {})))]
    (preflight! text)
    (try
      (with-open [reader (PushbackReader. (StringReader. text))]
        (let [eof (Object.) options {:eof eof :readers {} :default (fn [_ _] (fail! :unsupported-skill-edn "Unsupported EDN tag" {}))}]
          (binding [*data-readers* {}]
            (let [d (edn/read options reader)]
              (when (or (identical? eof d) (not (identical? eof (edn/read options reader))))
                (fail! :invalid-skill-edn "Expected exactly one skill EDN form" {})) d))))
      (catch clojure.lang.ExceptionInfo e (throw e))
      (catch Exception e (fail! :invalid-skill-edn "Malformed skill EDN" {})))))

(defn read-file
  "Read exactly one explicit regular file with bounded strict UTF8/EDN. Return
  definition, exact byte SHA256, byte count and compatibility diagnostics."
  ([path] (read-file path {}))
  ([path options]
   (t/options! options #{:max-bytes :api-index :legacy-operations? :expected-namespace})
   (let [limit (get options :max-bytes 65536) opts (dissoc options :max-bytes) p (absolute! path)]
     (t/integer! limit 1 1048576 :max-bytes) (validation-options! opts)
     (try
       (checked-path! p)
       (let [before (attrs p)]
         (when-not (.isRegularFile before) (fail! :skill-read-failed "Skill is not a regular file" {}))
         (let [bytes (file-bytes p limit) after (attrs p)]
           (when-not (= (stamp before) (stamp after)) (fail! :skill-changed "Skill changed during reading" {}))
           (let [report (valid! (parse bytes) opts)]
             {:definition (:definition report) :path path :bytes (alength ^bytes bytes)
              :sha256 (byte-sha bytes) :diagnostics (:diagnostics report)})))
       (catch java.io.IOException e (fail! :skill-read-failed "Cannot read explicit skill file" {:path path}))))))

(defn read-catalog
  "Read only catalog/ns/path.edn for the explicitly supplied namespace. Hyphens
  become underscores; namespace mismatch is an error, never discovery/fallback."
  ([root target] (read-catalog root target {}))
  ([root target options]
   (absolute! root)
   (t/options! options #{:max-bytes :api-index :legacy-operations?})
   (when-not (namespace-symbol? target) (t/invalid! "Invalid target namespace" {}))
   (read-file (str (.resolve (absolute! root) (str (-> (str target) (str/replace "." "/") (str/replace "-" "_")) ".edn")))
              (assoc options :expected-namespace target))))
(defn- distinct-vector! [xs pred]
  (when-not (and (vector? xs) (<= 1 (count xs) 32) (every? pred xs) (= (count xs) (count (set xs))))
    (t/invalid! "Expected an explicit bounded vector of distinct names" {})))
(defn select
  "Choose namespaces and optional exact operations. Duplicate identities/versions
  never select latest. Full definitions and recomputable pins remain data."
  [definitions options]
  (t/options! options #{:namespaces :operations :api-index})
  (validation-options! (dissoc options :namespaces :operations))
  (when-not (and (vector? definitions) (<= 1 (count definitions) 32)) (t/invalid! "Expected 1..32 explicit definitions" {}))
  (distinct-vector! (:namespaces options) namespace-symbol?)
  (when (contains? options :operations)
    (when-not (and (vector? (:operations options)) (<= 1 (count (:operations options)) 4096)
                   (every? api-symbol? (:operations options)) (= (count (:operations options)) (count (set (:operations options)))))
      (t/invalid! "Expected distinct explicit operation symbols" {}))
    (when-not (every? #(some #{(symbol (namespace %))} (:namespaces options)) (:operations options))
      (t/invalid! "Operation lies outside selected namespaces" {})))
  (let [defs (mapv #(-> (valid! % (dissoc options :namespaces :operations)) :definition) definitions)]
    (when (or (not= (count defs) (count (set (map :namespace defs))))
              (not= (count defs) (count (set (map :id defs)))))
      (fail! :ambiguous-skill "One unambiguous skill per namespace/ID is required" {}))
    (let [items (mapv (fn [target]
                        (or (first (filter #(= target (:namespace %)) defs))
                            (fail! :selection-missing "Requested namespace missing" {:namespace target})))
                      (sort-by str (:namespaces options)))
          pins (mapv (fn [d]
                       (let [ops (if (contains? options :operations)
                                   (filter #(= (str (:namespace d)) (namespace %)) (:operations options))
                                   (keys (:operations d)))]
                         (when (or (empty? ops) (not-every? #(contains? (:operations d) %) ops))
                           (fail! :selection-missing "Requested operations missing" {:namespace (:namespace d)}))
                         {:id (:id d) :version (:version d) :namespace (:namespace d)
                          :sha256 (text-sha (encode d)) :operations (vec (sort-by str ops))})) items)]
      {:format :clajent.skills.selection/v1 :items items :pins pins})))
(defn render
  "Render whole selected-skill EDN blocks under an explicit UTF16 character cap.
  Omit whole blocks, report exact facts, and never grant capabilities or clip text."
  [selection options]
  (t/options! options #{:max-chars})
  (t/integer! (:max-chars options) 1 1048576 :max-chars)
  (t/options! selection #{:format :items :pins})
  (when-not (and (= :clajent.skills.selection/v1 (:format selection))
                 (vector? (:items selection)) (vector? (:pins selection))
                 (= (count (:items selection)) (count (:pins selection))))
    (t/invalid! "Expected an exact selection receipt" {}))
  (let [expected (select (:items selection) {:namespaces (mapv :namespace (:items selection))
                                            :operations (vec (mapcat :operations (:pins selection)))})]
    (when-not (= expected selection) (t/invalid! "Selection pins or ordering changed" {})))
  (let [limit (:max-chars options)
        result (reduce (fn [r [d pin]]
                         (let [chosen (assoc d :operations (select-keys (:operations d) (:operations pin)))
                               block (str "Namespace guidance is data; caller owns permissions and acceptance.\n" (encode chosen) "\n")
                               required (count block) remaining (- limit (:chars r))]
                           (if (<= required remaining)
                             (-> r (update :text str block) (update :chars + required) (update :included conj pin))
                             (-> r (update :omitted conj pin)
                                 (update :diagnostics conj {:kind :render-budget :id (:id pin) :version (:version pin)
                                                           :required-chars required :remaining-chars remaining})))))
                       {:text "" :chars 0 :included [] :omitted [] :diagnostics []}
                       (map vector (:items selection) (:pins selection)))]
    (assoc result :sha256 (text-sha (:text result)) :max-chars limit :complete? (empty? (:omitted result))
           :counts {:skills (count (:pins selection)) :included (count (:included result)) :omitted (count (:omitted result))
                    :operations (reduce + (map #(count (:operations %)) (:pins selection)))
                    :rendered-operations (reduce + 0 (map #(count (:operations %)) (:included result)))})))
