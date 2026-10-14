# Packaging round2 proposal

Status: proposed defaults, pending owner acceptance. The first-release support boundary is accepted;
packaging choices below have not been adopted. Core cadence/features/hardening have since resumed.
This proposal round
creates documentation only: no root LICENSE, build alias/script, JAR/POM, tag, registry upload,
repository visibility change or main integration. The app stays saved on its own branch.

## Recommended choices

| Choice | Recommendation | Reason |
| --- | --- | --- |
| Library license | Apache-2.0 | Permissive reuse for embedded agent tooling, with an explicit patent grant |
| Maven/Clojars coordinate | io.github.joshrotenberg/clajent | Owner-scoped coordinate that matches the existing GitHub owner/project |
| First public target | 0.1.0 | Small supported text execution core with documented experimental extensions |
| Preview/local candidates | 0.1.0-alpha.1, alpha.2, ... | Identify exact candidate artifacts before the final support commitment |
| Build | Optional tools.build0.10.14 alias and root build.clj | Standard Clojure source-library JAR/POM; tooling isolated from runtime dependencies |

The namespace stays clajent.*. No execution API rename or feature follows from an artifact name.
Coordinates and version are recommendations, not an assertion that a registry name is available or
that Clojars group ownership is already verified.

## License

Recommend the unmodified [Apache License2.0](https://www.apache.org/licenses/LICENSE-2.0.txt).
Its permissive terms and explicit patent license suit a library intended to become part of other
agent tools. Once selected, install root LICENSE with the exact text and correct project attribution,
record Apache-2.0 in POM metadata, and include the license in the source JAR. Follow Apache's
[application guidance](https://apache.org/legal/apply-license.html); retain applicable notices.

The dashboard's existing MIT No Attribution/Hyperfiddle license belongs to that app's source. It
must not be copied as the portable library license or replaced by this round. Proposed root licensing
covers the portable library distribution; required third-party notices are checked when packaging.
No root license has been written in this proposal.

## Coordinates and distribution

Use io.github.joshrotenberg/clajent, with Maven groupId io.github.joshrotenberg and artifactId clajent.
Clojars documents io.github.<username> as a group verifiable through GitHub login in its
[verified group policy](https://github.com/clojars/clojars-web/wiki/Verified-Group-Names).
The authenticated account, coordinate availability and deployment authority must be checked before
any later upload. No credential/authentication or registry ownership action was performed here.

Primary distribution: one source JAR plus its POM and checksum. Include the full src/clajent tree,
including internal implementation and experimental public functions. The support audit identifies
which contracts are supported; packaging internals does not promote them to public API.

Explicit content allowlist:

- Production .clj sources from src; any future production resources must be separately reviewed.
- Generated Maven metadata under META-INF/maven/io.github.joshrotenberg/clajent.
- Root library LICENSE under META-INF and any applicable notices.

Exclude apps, examples, tests, fixture scripts, work, outputs, local state, authentication data,
private transcripts, caches, Git data and build output. Copy sources into a staging directory rather
than archiving the repository. No AOT or uberjar: consumers load the same Clojure source on JVM/BB.
Runtime dependencies remain org.clojure/clojure1.12.5 and org.clojure/data.json2.5.2. Malli/test/build/
Electric/app dependencies stay out of the consumer POM. Do not shade or bundle dependency JARs.

Docs/examples stay in the matching repository revision, with the canonical copyable examples in
README and docs/PUBLIC-API.md. They are not classpath exports in the library JAR. A later separate
source/docs archive may be useful; the current ignored reference ZIP is not the release artifact.
Private repository visibility and access remain unchanged until a separate release decision.

## Version and compatibility policy

Use [SemVer2.0.0](https://semver.org/spec/v2.0.0.html) with a deliberate pre-1.0 support policy:

- Target0.1.0 for the first release. Local previews use0.1.0-alpha.1, then increment the alpha number
  whenever the packaged candidate changes. Candidate creation does not imply tagging or publication.
- In a supported0.1.x line, preserve documented supported names, arities, input domains, required
  result meanings, ownership and error-kind/path contracts. Fixes become0.1.1,0.1.2, etc.
- Supported additions or breaking supported changes go into0.2.0 or a later minor line. Breaking
  changes require explicit migration notes. Adding keys to a closed result can break strict consumers;
  assess the actual shape contract instead of assuming all additions are compatible.
- Experimental changes remain possible, but every user-visible change is called out in release notes.
  Breaking experimental changes use a new minor line too; a patch should be safe to adopt.
- Raw provider payloads, experimental/internal paths, provider effectiveness and deployment-specific
  native settings retain the exclusions in docs/API-AUDIT.md. CLI upgrades require compatibility
  checks; library version numbers do not prove compatibility with every installed CLI version.
- Published versions are immutable. Corrections get a new version; never overwrite a registry artifact
  or move a published tag. A future1.0 requires a separate review of supported contracts and evidence.

Use one explicit version authority in the future build, proposed root release.edn with coordinate,
version and license metadata. A release commit advances that version; don't derive it from Git commit
counts or mutable branch names. Changelog entries distinguish supported, experimental and native
compatibility changes, and identify the exact checked candidate.

## Proposed local build setup

Add an isolated :build alias using tools.build0.10.14, the release listed by the
[official project](https://github.com/clojure/tools.build). The runtime deps map stays unchanged.
The [Clojure build guide](https://clojure.org/guides/tools_build) describes the tools.build basis,
POM/source copy/JAR workflow and -T invocation.

Draft alias fragment, to install only after acceptance:

```clojure
:build {:deps {io.github.clojure/tools.build {:mvn/version "0.10.14"}}
        :ns-default build}
```

Proposed root build.clj tasks:

| Task | Contract |
| --- | --- |
| clean | Remove only this worktree's target build directory |
| jar | Read the explicit release metadata; create a runtime-only basis, POM, staged source/license JAR and SHA-256 |
| check | Inspect content/dependency metadata and run isolated no-provider JVM/BB consumer checks |

Requiring build.clj launches nothing and does not resolve/download dependencies. Defer basis creation
until a build task runs. Check tasks do not need provider authentication or invoke installed CLIs.
POM records coordinate/version/license/description/source repository and only the production deps.
Source staging and the jar check use an allowlist, not .gitignore as the security boundary.

After implementation, the local commands would be:

```sh
clojure -Srepro -T:build clean
clojure -Srepro -T:build jar
clojure -Srepro -T:build check
```

Ignore /target/. Store candidate JAR/POM/checksum and a manifest of source revision, runtime versions,
validation outcomes and selected version there; never stage binaries. No install/deploy/publish task
or CI secret is needed for the first local packaging round. Builds from the same source must preserve
content; byte-for-byte reproducibility/timestamp policy is measured before claiming reproducible hashes.

## Clean-consumer acceptance gate

Once the choices and build are implemented, verify the candidate outside the checkout:

1. Inspect every archive entry, embedded/sidecar POM and runtime dependency. Verify SHA-256; make sure
   no app/test/example/private/raw/build content entered the archive.
2. Create a fresh JVM consumer directory with only a local JAR dependency and a no-provider script.
   Load all public namespaces and exercise pure core/session plans and prepared fixture-free data.
   Clojure's [deps.edn reference](https://clojure.org/reference/deps_edn) describes transitive deps from
   a local JAR's embedded pom.xml. Don't rely on this repository's src/examples/test classpath.
3. Load the same source JAR from a fresh Babashka consumer via --classpath. Verify public namespace
   loading and the same pure plans; bundled data.json compatibility remains an actual runtime check.
   If it needs a separate declared BB dependency, document/check that path rather than hiding it.
4. Check missing executable/auth/config failures with synthetic/local inputs only where useful.
   Installed agent CLIs and user-managed authentication remain prerequisites for real execution;
   packaging does not bundle agents, credentials, model access or hosted runtime state.
5. Retain the exact artifact and consumer evidence, then perform the exact-candidate review/integration
   gates in docs/RELEASE-READINESS.md. Publication is a subsequent explicit decision.

Future consumer examples, not executable installation instructions for an available artifact yet:

```clojure
;; JVM consumer deps.edn after the candidate exists:
{:deps {io.github.joshrotenberg/clajent
        {:local/root "/absolute/path/to/clajent-0.1.0-alpha.1.jar"}}}

;; Eventual registry dependency, only after an authorized publication:
{:deps {io.github.joshrotenberg/clajent {:mvn/version "0.1.0"}}}
```

```sh
# Future isolated source-JAR smoke, no provider call:
bb --classpath /absolute/path/to/clajent-0.1.0-alpha.1.jar \
  -e "(require 'clajent.claude 'clajent.codex 'clajent.core 'clajent.session 'clajent.work)"
```

## Evidence for this proposal

Official license/build/coordinate/version/dependency references were read; tools.build0.10.14 is a
source-verified recommendation, not a locally executed build. Only0.10.8 was found in the local
Maven cache. No dependency download, artifact build or external consumer test was performed.
Registry coordinate availability/ownership remains unverified. This proposal leaves the root license,
deps.edn, runtime sources, native test budgets, primary checkout and saved app candidate unchanged.
Round2's consumable-package gate is still open; round1's support boundary is accepted.
