(ns clajent.internal.redact
  "Secrets in transcript text replaced by [redacted:<kind>] before an agent
  reads them. The rules and their order are trovador's (src/redact.rs): the
  more specific shapes run first, so an Anthropic key is not reported as an
  OpenAI one."
  (:require [clojure.string :as str]))

(def ^:private rules
  ;; [kind pattern groups-kept anchors]: groups-kept leading groups stay in the
  ;; text. A rule runs only when one of its anchors occurs in the lowercased
  ;; text; every match contains an anchor, so the check changes no result and
  ;; skips most regex scans (redaction was most of the indexing time).
  [["private_key" #"(?s)-----BEGIN [A-Z ]*PRIVATE KEY-----.*?(?:-----END [A-Z ]*PRIVATE KEY-----|\z)" 0 ["private key-----"]]
   ["anthropic" #"sk-ant-[A-Za-z0-9_-]{20,}" 0 ["sk-ant-"]]
   ["openai" #"\bsk-(?:proj-|svcacct-)?[A-Za-z0-9_-]{20,}" 0 ["sk-"]]
   ["github" #"\b(?:gh[pousr]_[A-Za-z0-9]{30,}|github_pat_[A-Za-z0-9_]{40,})" 0 ["ghp_" "gho_" "ghu_" "ghs_" "ghr_" "github_pat_"]]
   ["aws" #"\b(?:AKIA|ASIA)[0-9A-Z]{16}\b" 0 ["akia" "asia"]]
   ["slack" #"\bxox[abposr]-[A-Za-z0-9-]{10,}" 0 ["xox"]]
   ["google" #"\bAIza[0-9A-Za-z_-]{35}" 0 ["aiza"]]
   ["jwt" #"\beyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}" 0 ["eyj"]]
   ["bearer" #"(?i)(\bbearer\s+)([A-Za-z0-9._~+/=-]{16,})" 1 ["bearer"]]
   ;; the name may be quoted, and the quotes escaped, as in JSON tool arguments
   ["assignment" #"(?i)(\b[A-Z0-9_.-]*(?:SECRET|TOKEN|PASSWORD|PASSWD|API[_-]?KEY|ACCESS[_-]?KEY|PRIVATE[_-]?KEY)[A-Z0-9_.-]*(?:\\?[\"'])?\s*[=:]\s*(?:\\?[\"'])?)([^\s\"'`,;\\]{6,})" 1
    ["secret" "token" "passw" "key"]]])

(defn redact
  "s with every secret replaced by [redacted:<kind>]; nil stays nil."
  [s]
  (when s
    (let [lower (str/lower-case s)]
      (reduce (fn [text [kind re keep anchors]]
                (if-not (some #(str/includes? lower %) anchors)
                  text
                  (str/replace text re
                               (fn [m]
                                 (let [m (if (string? m) [m] m)
                                       whole (first m)
                                       value (nth m (inc keep) whole)]
                                   ;; max_tokens: 4000 names a token but is not one, and a value an
                                   ;; earlier rule replaced keeps its more specific kind
                                   (if (and (= kind "assignment")
                                            (or (re-matches #"\d+" value) (str/starts-with? value "[redacted:")))
                                     whole
                                     (str (apply str (take keep (rest m))) "[redacted:" kind "]")))))))
              s rules))))
