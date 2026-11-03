(ns clajent.cli.schema
  "JSON Schema files a caller gives for structured output, and the strict form
  Codex requires, for the extract recipe and cj agent --schema.

  read-file reads one schema from a file, JSON or EDN; check refuses what
  strict cannot make strict; read-schema does both; strict makes it strict."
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

;; Check

(def unsupported
  "Schema keywords check rejects: strict cannot reach the object schemas
  under them, so those would reach the provider without additionalProperties
  false or a complete required, and extract's local check cannot evaluate
  them."
  #{"$ref" "$dynamicRef" "$recursiveRef" "$defs" "definitions" "oneOf" "allOf" "not" "if" "then" "else"
    "prefixItems" "additionalItems" "contains" "patternProperties" "propertyNames"
    "dependencies" "dependentSchemas" "unevaluatedItems" "unevaluatedProperties"})

(def types "The JSON Schema type names." #{"object" "array" "string" "integer" "number" "boolean" "null"})

(defn- regex-error
  "nil when text compiles as a Java regular expression, else the first line of
  why not, such as \"Unclosed group near index 1\"."
  [text]
  (try (re-pattern text) nil
       (catch java.util.regex.PatternSyntaxException e
         (first (str/split-lines (ex-message e))))))

(def value-keywords
  "The value keywords check checks, as keyword -> [what its value must be, a
  test of the value]. pattern must also compile as a Java regular
  expression, which is close to the ECMA-262 syntax JSON Schema names but not
  the same: Java rejects some patterns ECMA-262 accepts, such as [^], code
  point escapes like \\u{1F600} and group names with _, and accepts some it
  rejects. strict passes these keywords through and extract's local check
  does not evaluate them, so a bad value would reach the provider. A keyword
  that is not here, not in unsupported and not one of the structural
  keywords (type, properties, required, items, anyOf, enum, const,
  additionalProperties) passes through unchecked and unchanged: default,
  examples, $schema, $comment, and keywords check does not know."
  (let [text ["a string" string?]
        size ["a non-negative integer" #(and (integer? %) (not (neg? %)))]
        bound ["a number" number?]]
    {"title" text "description" text "format" text "pattern" text
     "minLength" size "maxLength" size "minItems" size "maxItems" size
     "minimum" bound "maximum" bound "exclusiveMinimum" bound "exclusiveMaximum" bound
     "multipleOf" ["a number greater than 0" #(and (number? %) (pos? %))]}))

(defn json-data?
  "Whether x is JSON data: string keys, vectors for arrays, finite numbers."
  [x]
  (cond
    (or (nil? x) (string? x) (boolean? x)) true
    (number? x) (and (not (ratio? x)) (or (not (float? x)) (Double/isFinite (double x))))
    (map? x) (every? (fn [[k v]] (and (string? k) (json-data? v))) x)
    (vector? x) (every? json-data? x)
    :else false))

(defn- errors
  "What check refuses in s, a schema at path in the schema, as [path message]
  pairs, outermost first; who names the caller in a message about an
  unsupported keyword. Value keywords are checked by the kind of their value
  (see value-keywords); other keywords are not looked at."
  [s path who]
  (if-not (map? s)
    [[path "expected a schema object"]]
    (let [t (get s "type")
          props (get s "properties")
          required (get s "required")
          any-of (get s "anyOf")
          bad (sort (filter #(contains? s %) unsupported))]
      (concat
       (when (seq bad)
         [[path (str "uses " (str/join ", " bad) ", which " who " does not support")]])
       (when-not (or (not (contains? s "type")) (contains? types t) (and (vector? t) (seq t) (every? types t)))
         [[path (str "\"type\" must be one of " (str/join ", " (sort types)) ", or an array of them")]])
       (when (and (contains? s "enum") (not (vector? (get s "enum"))))
         [[path "\"enum\" must be an array"]])
       (when (and (contains? s "required") (not (and (vector? required) (every? string? required))))
         [[path "\"required\" must be an array of property names"]])
       (when (and (contains? s "properties") (not (map? props)))
         [[path "\"properties\" must be an object"]])
       (when (and (contains? s "additionalProperties") (not (false? (get s "additionalProperties"))))
         [[path "additionalProperties must be false or left out; strict mode cannot express a free-form object"]])
       (when (and (object? s) (not (and (map? props) (seq props))))
         [[path "an object schema needs properties; strict mode cannot express a free-form object"]])
       (when (and (contains? s "anyOf") (not (and (vector? any-of) (seq any-of))))
         [[path "\"anyOf\" must be a nonempty array"]])
       (for [k (sort (keys value-keywords))
             :let [[what ok?] (get value-keywords k)]
             :when (and (contains? s k) (not (ok? (get s k))))]
         [path (str "\"" k "\" must be " what)])
       (when-let [why (and (string? (get s "pattern")) (regex-error (get s "pattern")))]
         [[path (str "\"pattern\" must compile as a Java regular expression: " why)]])
       (when (map? props)
         (mapcat (fn [[k v]] (errors v (conj path "properties" k) who)) props))
       (when (contains? s "items")
         (errors (get s "items") (conj path "items") who))
       (when (vector? any-of)
         (mapcat (fn [i v] (errors v (conj path "anyOf" i) who)) (range) any-of))))))

(defn check
  "schema, a value read-file read from the file at path, given as flag, when
  strict can make it strict: one value of JSON data, an object schema with
  \"type\" \"object\" and at least one property, whose nested schemas, under
  properties, items and anyOf, use none of unsupported, have a type among
  types, give value-keywords valid values, and as objects have properties
  and additionalProperties false or left out. Otherwise throws
  :invalid-input (see invalid!), with :path, where in the schema, when the
  problem is inside it; who, such as \"extract\", names the caller in the
  message for an unsupported keyword."
  [schema flag path who]
  (let [props (when (map? schema) (get schema "properties"))]
    (when-not (json-data? schema)
      (invalid! flag path "expected JSON data: no symbols, sets, lists or non-finite numbers"))
    (when-not (and (map? schema) (= "object" (get schema "type")))
      (invalid! flag path "expected a JSON Schema object with \"type\" \"object\""))
    (when-not (and (map? props) (seq props))
      (invalid! flag path "expected \"properties\" naming at least one field"))
    (when-let [[at message] (first (errors schema [] who))]
      (invalid! flag path at message))
    schema))

(defn read-schema
  "The JSON Schema in the file at path, given as flag, read with read-file
  and checked with check for who."
  [cwd flag path who]
  (check (read-file cwd flag path) flag path who))
