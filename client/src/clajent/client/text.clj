(ns clajent.client.text
  "Tasks as text for people and agents: receipts and wait results, shared by
   the CLI and the MCP server."
  (:require
   [clojure.string :as str]))

(defn seconds [ms] (when ms (format "%.1fs" (/ ms 1000.0))))

(defn- indent [prefix text]
  (str/join "\n" (map-indexed (fn [i l] (str (if (zero? i) prefix (apply str (repeat (count prefix) " "))) l))
                              (str/split-lines (str text)))))

(defn- check-line [{:keys [status exit-code duration-ms]}]
  (str "check " (name status) (when exit-code (str " (exit " exit-code ", " duration-ms "ms)"))))

(defn receipt-text
  "A receipt for people and agents to read."
  [{:keys [id status reason provider model profile cwd worktree changes attempts approvals answer duration-ms]}]
  (str/join
   "\n"
   (concat
    [(str id "  " (name status) "  " (some-> provider name) (when model (str " " model))
          "  profile " (some-> profile name) (when duration-ms (str "  " (seconds duration-ms))))]
    [(str "  cwd       " cwd)]
    (when worktree
      [(str "  worktree  branch " (:branch worktree) " from " (subs (:base-sha worktree) 0 7) " at " (:path worktree))])
    (for [{:keys [n turn check]} attempts]
      (str "  attempt " n " " (some-> (:status turn) name) (when (:error turn) (str " (" (:error turn) ")"))
           (when check (str "; " (check-line check)))))
    (for [{:keys [decision tool detail by]} approvals]
      (str "  " (name decision) "     " tool " " (pr-str detail) " by " by))
    (when changes
      (let [{:keys [commits files untracked dirty diff-stat]} changes]
        (cond-> [(str "  changes   " (count commits) " commits, " (count files) " files changed"
                      (when (seq untracked) (str ", untracked: " (str/join ", " untracked)))
                      (when dirty "; uncommitted changes"))]
          (seq commits) (into (map #(str "            " (subs (:sha %) 0 7) " " (:subject %)) commits))
          (seq diff-stat) (conj (indent "            " diff-stat)))))
    (when reason [(str "  reason    " reason)])
    (when answer [(indent "  answer    " answer)]))))

(defn wait-text
  "What a wait returned, with how to move each task along: hints is
   {:answer (fn [task-id request-id]) :wait (fn [task-ids])} returning the
   command or call to suggest."
  [{:keys [finished needs-input running]} {:keys [answer wait]}]
  (str/join
   "\n"
   (concat
    (when (seq finished) (cons "finished" (map #(indent "  " (receipt-text %)) finished)))
    (when (seq needs-input)
      (cons "needs input"
            (for [{id :task/id :keys [requests]} needs-input
                  {:keys [request-id tool detail deadline]} requests]
              (str "  " id "  request " (pr-str request-id) "  " tool " " (pr-str detail)
                   "  denied in " (seconds (max 0 (- deadline (System/currentTimeMillis))))
                   "\n    answer with: " (answer id request-id)))))
    (when (seq running) [(str "running   " (str/join " " running) "\n  wait again with: " (wait running))]))))

