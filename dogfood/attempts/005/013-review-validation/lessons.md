# Repeat the isolated review probes after repair

The saved caller-owned Clajent workflow repeated all review cases in fresh BB
and JVM processes and explicitly checked the expected repaired outcomes. Both
retained the candidate ID for nested-record failure; JVM retained StackOverflowError
as the cause while BB retained its ordinary validation cause. Dangling final and
ancestor roots returned the same empty page, and exact lookup remained nil.

The probe confirmed an actually uppercase UUID.edn directory entry through a
two-step rename. Query failed with invalid-record-name, canonical ID and actual
filename on both runtimes. Source hashes stayed unchanged. These checks establish
the new behavior; host workflow completion alone would not have done so.
