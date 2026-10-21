# Focused source passed with caller-independent rendering

BB/JVM each passed13tests/87assertions, zero failures/errors. Explicit print
bindings make validation, canonical pins and rendering independent of caller
print-length/level/meta/readably/namespace-map choices. Strict UTF8/EDN, source
change/symlink, schema/legacy/unknown-revision, API-index, selection and exact
whole-block limits remain green. Source unchanged, captures complete/untruncated,
cleanup complete and terminal history exact. Selected taskv5/contextv2/procv4 and
008/042/041/038 lessons are retained; older versions remain byte-identical.

Next committed-source consumer runs use public read/select/render on runv1/taskv5,
retain raw versus canonical hashes and exact rendered context, then inspect all
eight explicitly named current catalog entries. No provider is invoked by these
checks. Manual manifest/file operations remain a bootstrap gap; skill selection/
rendering will be replaced by the public runtime in new opt-in review attempts.
