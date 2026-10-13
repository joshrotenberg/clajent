(ns clajent.internal.codex-policy
  "Supported native approval and sandbox setting shapes; validation grants no permissions."
  (:require [clojure.string :as str])
  (:import (java.io File)))

(def reviewers #{"user" "auto_review" "guardian_subagent"})

(defn approval-policy?
  "Existing thread policy domain, shared with turn overrides. Nullability belongs
  to each request field, not this predicate; preserve exact strings/flags."
  [x]
  (or (#{"untrusted" "on-request" "never"} x)
      (and (map? x) (= #{"granular"} (set (keys x)))
           (let [g (get x "granular")
                 required #{"sandbox_approval" "rules" "mcp_elicitations"}
                 allowed (into required ["request_permissions" "skill_approval"])]
             (and (map? g) (every? #(contains? g %) required)
                  (every? allowed (keys g)) (every? boolean? (vals g)))))))

(defn- absolute-root? [x]
  ;; A lexical local boundary only: do not normalize or inspect the filesystem.
  (and (string? x) (not (str/includes? x "\u0000")) (.isAbsolute (File. ^String x))))

(defn sandbox-policy?
  "Closed client-supported tagged JSON subset. Optional fields remain absent;
  native extensions, defaults and effective permission enforcement are not inferred."
  [x]
  (and (map? x) (not (record? x))
       (let [fields (case (get x "type")
                      "dangerFullAccess" {}
                      "readOnly" {"networkAccess" boolean?}
                      "externalSandbox" {"networkAccess" #(contains? #{"restricted" "enabled"} %)}
                      "workspaceWrite" {"networkAccess" boolean? "excludeSlashTmp" boolean?
                                        "excludeTmpdirEnvVar" boolean?
                                        "writableRoots" #(and (vector? %) (every? absolute-root? %))}
                      nil)]
         (and (some? fields)
              (every? (conj (set (keys fields)) "type") (keys x))
              (every? (fn [[key pred]] (or (not (contains? x key)) (pred (get x key)))) fields)))))
