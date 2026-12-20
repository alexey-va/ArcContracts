#!/usr/bin/env bash
set -euo pipefail

shopt -s nullglob
candidates=(build/libs/ArcContracts-*.jar)
production_jars=()
for candidate in "${candidates[@]}"; do
  [[ "$candidate" == *-plain.jar ]] || production_jars+=("$candidate")
done

[[ ${#production_jars[@]} -eq 1 ]] || {
  printf 'Expected exactly one production ArcContracts JAR, found %s\n' "${#production_jars[@]}" >&2
  exit 1
}

jar_path="${production_jars[0]}"
[[ -s "$jar_path" ]] || { printf 'Production JAR is empty: %s\n' "$jar_path" >&2; exit 1; }

entries="$(mktemp)"
descriptor="$(mktemp)"
trap 'rm -f "$entries" "$descriptor"' EXIT
jar tf "$jar_path" > "$entries"
unzip -p "$jar_path" plugin.yml > "$descriptor"
grep -Fxq 'name: ArcContracts' "$descriptor"
version=$(sed -n 's/^pluginVersion=//p' gradle.properties)
[[ -n "$version" && "$jar_path" == "build/libs/ArcContracts-$version.jar" ]] || {
  printf 'Production JAR name does not match pluginVersion: %s\n' "$jar_path" >&2
  exit 1
}
declared_version=$(sed -n 's/^version:[[:space:]]*//p' "$descriptor")
[[ "$declared_version" == "$version" || "$declared_version" == "'$version'" || "$declared_version" == "\"$version\"" ]] || {
  printf 'plugin.yml does not declare version %s\n' "$version" >&2
  exit 1
}
grep -Fxq 'ru/arc/contracts/ArcContractsPlugin.class' "$entries" || {
  printf 'Production JAR is missing ru/arc/contracts/ArcContractsPlugin.class\n' >&2
  exit 1
}
grep -Fxq 'main: ru.arc.contracts.ArcContractsPlugin' "$descriptor"
grep -Fxq '  - ARC' "$descriptor"
grep -Fxq '  - ItemsAdder' "$descriptor"
grep -Fxq '  - CustomFishing' "$descriptor"
grep -Fxq '  - packetevents' "$descriptor"
if grep -Eq '^(com/github/retrooper/packetevents/|io/github/retrooper/packetevents/)' "$entries"; then
  printf 'Production JAR embeds the packet transport.\n' >&2
  exit 1
fi
grep -Fxq 'kotlin/collections/CollectionsKt.class' "$entries"
if grep -Eq '^(dev/lone/itemsadder/|net/momirealms/customfishing/)' "$entries"; then
  printf 'Production JAR embeds an optional item provider.\n' >&2
  exit 1
fi

if grep -Eq '^(ru/arc/contracts/api/|ru/arc/paper/api/|ru/arc/paper/packet/PaperVisualPacketRuntime[^/]*\.class$|ru/arc/paper/runtime/PaperNativeCleanupServiceProvider[^/]*\.class$|ru/arc/paper/sql/(PaperSqlServiceProvider|SharedPaperSqlService)[^/]*\.class$|ru/arc/paper/redis/(PaperRedisServiceProvider|SharedPaperRedisService)[^/]*\.class$|ru/arc/paper/metrics/PaperArcMetricsProvider[^/]*\.class$|ru/arc/metrics/core/ArcMetricsRuntime[^/]*\.class$|ru/arc/contractfixture/|org/bukkit/|io/papermc/)' "$entries"; then
  printf 'Production JAR embeds a host-owned API/provider, test fixture, or server-provided Paper class.\n' >&2
  exit 1
fi

contracts_metrics_bytecode="$(javap -classpath "$jar_path" -verbose ru.arc.contracts.ContractsMetrics)"
metric_point_constructor_refs="$(grep -E 'Methodref .*ru/arc/metrics/core/MetricPoint\."<init>":' <<<"$contracts_metrics_bytecode" || true)"
if [[ -z "$metric_point_constructor_refs" ]] || ! grep -Fqv 'DefaultConstructorMarker' <<<"$metric_point_constructor_refs"; then
  printf 'Could not find a normal MetricPoint constructor reference in ContractsMetrics bytecode.\n' >&2
  exit 1
fi
if grep -Fq 'DefaultConstructorMarker' <<<"$metric_point_constructor_refs"; then
  printf 'ContractsMetrics calls the host MetricPoint constructor with Kotlin DefaultConstructorMarker; pass every argument explicitly.\n' >&2
  exit 1
fi

printf 'Verified production JAR: %s\n' "$jar_path"
