{
  schema_version: 1,
  source: {
    repository: "nhooey/agent-harness-specs",
    artifact: "dist/registry.json",
    rev: $rev
  },
  harnesses: (.harnesses | keys | sort),
  discovery: {
    artifact_classes: (.canonical.discovery.artifact_classes | keys | sort),
    scopes: (.canonical.discovery.scopes | keys | sort),
    root_env_overrides: (
      .canonical.discovery.root_env_overrides
      | to_entries
      | sort_by(.key)
      | map({
          key: .key,
          value: {
            harness: .value.harness,
            replaces: .value.replaces
          }
        })
      | from_entries
    )
  },
  lifecycle: {
    events: (.canonical.lifecycle.events | keys | sort),
    capabilities: (.canonical.lifecycle.capabilities | keys | sort),
    hook_modes: .canonical.lifecycle.hook_modes
  },
  observability: {
    signals: (.canonical.observability.signals | keys | sort)
  },
  harness_metadata: (
    .harnesses
    | to_entries
    | sort_by(.key)
    | map({
        key: .key,
        value: {
          display_name: .value.meta.display_name,
          vendor: .value.meta.vendor,
          domains: (.value | keys | map(select(. != "meta")) | sort)
        }
      })
    | from_entries
  )
}
