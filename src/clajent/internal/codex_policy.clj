(ns clajent.internal.codex-policy
  "Shared native approval setting shapes. Neither validation nor mapping grants approval.")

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
