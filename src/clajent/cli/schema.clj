(ns clajent.cli.schema
  "JSON Schema files a caller gives for structured output, and the strict form
  Codex requires, for the extract recipe and cj agent --schema.

  read-file reads one schema from a file, JSON or EDN; strict makes it strict."
  (:require [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.walk :as walk]))

(defn- add [xs x] (if (some #(= x %) xs) (vec xs) (conj (vec xs) x)))

(defn object?
  "Whether s, a schema with string keys, describes an object: it has
  properties, or its type is or includes \"object\"."
  [s]
  (let [t (get s "type")]
    (or (map? (get s "properties")) (= "object" t) (and (sequential? t) (some #{"object"} t)))))

(defn nullable
  "s allowing null too: \"null\" added to its type, nil to its enum and
  {\"type\" \"null\"} to its anyOf. A schema with const, or with none of type,
  enum and anyOf, becomes {\"anyOf\" [s {\"type\" \"null\"}]}."
  [s]
  (let [t (get s "type")]
    (if (or (contains? s "const") (not-any? #(contains? s %) ["type" "enum" "anyOf"]))
      {"anyOf" [s {"type" "null"}]}
      (cond-> s
        (string? t) (assoc "type" (if (= "null" t) t [t "null"]))
        (sequential? t) (update "type" add "null")
        (sequential? (get s "enum")) (update "enum" add nil)
        (sequential? (get s "anyOf")) (update "anyOf" add {"type" "null"})))))

(defn strict
  "schema, with string keys as read-file returns it, in the strict form Codex
  requires: every object schema sets additionalProperties false and lists all
  of its properties in required, first those it required, in its order, then
  the others sorted by name. A property it did not require becomes nullable
  (see nullable), so the turn can say it has no value for it. Applies to
  nested properties, items and anyOf. Idempotent."
  [schema]
  (letfn [(strict-1 [s]
            (if-not (map? s)
              s
              (let [s (cond-> s
                        (contains? s "items") (update "items" strict-1)
                        (sequential? (get s "anyOf")) (update "anyOf" #(mapv strict-1 %)))]
                (if-not (object? s)
                  s
                  (let [props (let [p (get s "properties")] (if (map? p) p {}))
                        required (vec (distinct (filter #(contains? props %) (get s "required"))))
                        names (into required (sort (remove (set required) (keys props))))]
                    (assoc s
                           "additionalProperties" false
                           "required" names
                           "properties" (reduce-kv (fn [acc k v]
                                                     (assoc acc k (cond-> (strict-1 v)
                                                                    (and (map? v) (not (some #{k} required))) nullable)))
                                                   props props)))))))]
    (strict-1 schema)))

(defn read-one
  "The one value in text, JSON when json?, else EDN. Throws when text is empty
  or has more after the value."
  [text json?]
  (with-open [r (java.io.PushbackReader. (java.io.StringReader. text) 64)]
    (let [eof (Object.)
          read #(if json? (json/read r :eof-error? false :eof-value eof) (edn/read {:eof eof} r))
          value (read)]
      (when (identical? eof value) (throw (ex-info "it is empty" {})))
      (when-not (identical? eof (read)) (throw (ex-info "expected one value, found more after it" {})))
      value)))

(defn invalid!
  "Throw :invalid-input for the schema file at path, given as flag (such as
  \"--schema\"): the message names both, and at, when given, where in the
  schema the problem is ([] for the root)."
  ([flag path message] (invalid! flag path nil message))
  ([flag path at message]
   (throw (ex-info (str flag " " path ": " (when at (str "at " (if (seq at) (pr-str at) "the root") ", ")) message)
                   (cond-> {:kind :invalid-input :argument (keyword (str/replace flag #"^--" "")) :file path}
                     at (assoc :path at))))))

(defn read-file
  "The one value in the file at path (relative to cwd, or absolute), given as
  flag: JSON when its name ends in .json, else EDN with keywords read as
  strings, so {:type :object} reads as {\"type\" \"object\"}. Throws
  :invalid-input (see invalid!) when it is not a file or not one readable
  value. It does not check that the value is a schema."
  [cwd flag path]
  (let [f (if (.isAbsolute (io/file path)) (io/file path) (io/file cwd path))
        _ (when-not (.isFile f) (invalid! flag path "not a file"))
        text (slurp f :encoding "UTF-8")
        json? (str/ends-with? (str/lower-case path) ".json")]
    (try
      (cond->> (read-one text json?)
        (not json?) (walk/postwalk #(if (keyword? %) (subs (str %) 1) %)))
      (catch Exception e
        (invalid! flag path (str "cannot be read: " (ex-message e)))))))
