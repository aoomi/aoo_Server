#!/bin/sh
set -eu
root=$(CDPATH= cd -- "$(dirname -- "$0")/../../.." && pwd)
cd "$root"
: "${AOO_SOURCE_REVISION:?AOO_SOURCE_REVISION is required for release provenance}"
: "${AOO_PIPELINE_ID:?AOO_PIPELINE_ID is required for release provenance}"
case "$AOO_SOURCE_REVISION" in ''|*[!0-9a-f]*) echo "invalid source revision" >&2; exit 1;; esac
[ "${#AOO_SOURCE_REVISION}" -eq 40 ] || { echo "expected full source commit" >&2; exit 1; }
ruby engineering/audit/tool-inputs/legacy-protocol-ledger/verify_ledger.rb
tool=engineering/build/tool-inputs/aoo-build-version.rb
revision=$(ruby "$tool")
case "$revision" in *-SNAPSHOT) echo "release revision must not be a SNAPSHOT" >&2; exit 1;; esac
# Dependencies bind all reactor POM files, wrapper/maven-wrapper.properties and pnpm-lock.yaml.
# Configuration binds deploy, database/migrations, protocol and the configuration sources.
dependency_digest=$(ruby "$tool" dependencies)
config_digest=$(ruby "$tool" configuration)
export SOURCE_DATE_EPOCH=${SOURCE_DATE_EPOCH:-1787414400}
exec ./mvnw "-Drevision=$revision" "-Dproject.build.outputTimestamp=$SOURCE_DATE_EPOCH" \
  "-Daoo.source.revision=$AOO_SOURCE_REVISION" "-Daoo.pipeline.id=$AOO_PIPELINE_ID" \
  "-Daoo.dependency.lock.sha256=$dependency_digest" "-Daoo.config.sha256=$config_digest" "$@"
