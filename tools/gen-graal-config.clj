#!/usr/bin/env bb

;; Generate `resources/META-INF/native-image/` metadata for GraalVM `native-image`
;; by running the compiled `citena-jvm` uberjar under the official GraalVM
;; tracing agent across `spec/fixtures/` plus error, `recover`, `pairs`, `drift`,
;; `schema`, and `synth` CLI paths.

(require '[babashka.fs :as fs]
         '[babashka.process :as proc]
         '[cheshire.core :as json]
         '[clj-yaml.core :as yaml]
         '[clojure.string :as str])

(defn- sh-checked
  [args]
  (let [{:keys [exit out err] :as res} (proc/sh args)]
    (when-not (zero? exit)
      (binding [*out* *err*]
        (println "Command failed:" (str/join " " args))
        (when-not (str/blank? out) (println out))
        (when-not (str/blank? err) (println err)))
      (System/exit exit))
    res))

(defn- resolve-graal-java
  []
  (if-let [home (System/getenv "GRAALVM_HOME")]
    (str (fs/path home "bin" "java"))
    (let [{:keys [out]}
          (sh-checked ["nix" "build" "--no-link" "--print-out-paths" "--impure" "--expr"
                       "(let f = builtins.getFlake (toString ./.); in (import f.inputs.nixpkgs { system = builtins.currentSystem; }).graalvmPackages.graalvm-ce)"])]
      (str (fs/path (str/trim out) "bin" "java")))))

(defn- resolve-uberjar
  []
  (let [{:keys [out]}
        (sh-checked ["nix" "build" "--no-link" "--print-out-paths" ".#citena-jvm"])
        out-dir (str/trim out)]
    (str/trim (slurp (str (fs/path out-dir "nix-support" "jar-path"))))))

(defn- run-agent!
  [graal-java jar config-dir cli-args]
  (let [cmd (into [graal-java
                   (str "-agentlib:native-image-agent=config-merge-dir=" config-dir)
                   "-jar" jar]
                  cli-args)
        {:keys [exit]} (proc/sh cmd)]
    exit))

(defn- fixture-source-specs
  [dir case-spec]
  (cond
    (seq (:sources_mounts case-spec))
    (mapv (fn [{:keys [source_id sources_dir]}]
            (str source_id "=" (str (fs/path dir sources_dir))))
          (:sources_mounts case-spec))

    (and (:sources_dir case-spec) (:source_id case-spec))
    [(str (:source_id case-spec) "=" (str (fs/path dir (:sources_dir case-spec))))]

    :else []))

(defn- exercise-fixture!
  [run! tmp-root dir]
  (let [case-spec (yaml/parse-string (slurp (str (fs/path dir "case.yaml"))))
        source-args (vec (mapcat (fn [spec] ["--source" spec])
                                 (fixture-source-specs dir case-spec)))]
    (case (:kind case-spec)
      "verify"
      (do
        (run! (concat ["verify" "--project" (str dir) "--format" "json"]
                      source-args
                      (when (:as_of case-spec) ["--as-of" (str (:as_of case-spec))])
                      (when (:strict case-spec) ["--strict"])
                      (when (:full_audit case-spec) ["--full-audit"])))
        (run! (concat ["verify" "--project" (str dir) "--format" "human"] source-args))
        (run! (concat ["drift" "--project" (str dir) "--format" "json"] source-args))
        (run! (concat ["drift" "--project" (str dir) "--format" "human" "--show-suppressed"] source-args))
        (run! (concat ["recover" "--project" (str dir) "--format" "json"] source-args))
        (run! (concat ["recover" "--project" (str dir) "--format" "human"] source-args)))

      "build"
      (let [out-dir (str (fs/create-temp-dir {:dir tmp-root :prefix "build-"}))]
        (run! (concat ["build" "--project" (str dir) "--out" out-dir] source-args))
        (run! (concat ["build" "--project" (str dir) "--out" out-dir "--check" "--format" "json"] source-args)))

      "graph"
      (let [out-dir (str (fs/create-temp-dir {:dir tmp-root :prefix "graph-"}))]
        (run! ["provenance" "--project" (str dir) "--query" "report"])
        (run! ["provenance" "--project" (str dir) "--query" "clusters" "--format" "json"])
        (run! ["provenance" "--project" (str dir) "--query" "frontier" "--format" "json"])
        (when-let [target (:blast_radius_target case-spec)]
          (run! ["provenance" "--project" (str dir) "--query" "blast-radius"
                 "--target" (str target) "--format" "json"]))
        (run! ["pairs" "--project" (str dir) "--format" "json"])
        (run! ["pairs" "--project" (str dir) "--format" "human"])
        (run! ["build" "--project" (str dir) "--out" out-dir]))

      "schema-bundle"
      (let [out-dir (str (fs/create-temp-dir {:dir tmp-root :prefix "bundle-"}))
            out-file (str (fs/path out-dir "bundled.schema.json"))
            template-path (str (fs/path dir (:template case-spec)))
            open-args (if (:open_allof case-spec) ["--open-allof"] [])]
        (run! (concat ["schema" "bundle" "--input" template-path "--out" out-file] open-args))
        (run! (concat ["schema" "bundle" "--input" template-path "--out" out-file "--check"] open-args)))

      "pin"
      (let [base-args (concat ["pin"]
                              source-args
                              (when-let [sf (:sources_file case-spec)]
                                ["--sources" (str (fs/path dir sf))])
                              ["--source-id" (str (:source_id case-spec))
                               "--path" (str (:path case-spec))]
                              (when-let [cm (:citation_mode case-spec)] ["--mode" (str cm)])
                              (when-let [sel (:html_selector case-spec)] ["--html-selector" (str sel)])
                              (mapcat (fn [ex] ["--exclude" (str ex)]) (:exclude case-spec))
                              (when-let [co (:container_occurrence case-spec)]
                                ["--container-occurrence" (str co)])
                              (when-let [os (:output_scope case-spec)]
                                (case (:kind os)
                                  "columns"
                                  (concat ["--scope-columns" (str/join "," (map str (:columns os)))]
                                          (when-let [d (:delimiter os)] ["--scope-delimiter" (str d)])
                                          (when (contains? os :header_row) ["--scope-header-row" (str (:header_row os))])
                                          (when-let [kc (:key_column os)] ["--scope-key-column" (str kc)])
                                          (when-let [rk (:row_key os)] ["--scope-row-key" (str rk)])
                                          (when-let [j (:join os)] ["--scope-join" (str j)]))
                                  "json_pointer" ["--scope-pointer" (str (:pointer os))]
                                  "border_section" ["--scope-start" (str (:start os)) "--scope-end" (str (:end os))]
                                  []))
                              (when-let [ex (:exact case-spec)] ["--exact" (str ex)])
                              (when-let [st (:start case-spec)] ["--start" (str st)])
                              (when-let [en (:end case-spec)] ["--end" (str en)])
                              (when-let [mm (:match_mode case-spec)] ["--match-mode" (str mm)])
                              (when-let [occ (:occurrence case-spec)] ["--occurrence" (str occ)])
                              (when (:auto_borders case-spec) ["--auto-borders"]))]
        (run! base-args)
        (run! (concat base-args ["--format" "json"]))
        (run! (concat base-args ["--format" "human" "--preview"])))

      "snapshot-check"
      (let [cand-path (str (fs/path dir (:candidate case-spec)))]
        (run! (concat ["snapshot" "check" "--project" (str dir)
                       "--source-id" (str (:source_id case-spec))
                       "--candidate" cand-path
                       "--format" "json"]
                      source-args
                      (when-let [p (:path case-spec)] ["--path" (str p)])
                      (when (:kernel_only case-spec) ["--kernel-only"])))
        (run! (concat ["snapshot" "check" "--project" (str dir)
                       "--source-id" (str (:source_id case-spec))
                       "--candidate" cand-path
                       "--format" "human"]
                      source-args
                      (when-let [p (:path case-spec)] ["--path" (str p)]))))

      ;; markdown fixtures are in-process parity fixtures; ignore in CLI loop
      nil)))

(let [graal-java (resolve-graal-java)
      jar (resolve-uberjar)
      tmp-root (fs/create-temp-dir {:prefix "citena-graal-agent-"})
      stage-config (str (fs/path tmp-root "native-image"))
      target-config (fs/path "resources" "META-INF" "native-image")]
  (try
    (fs/create-dirs stage-config)
    (let [run! (fn [args] (run-agent! graal-java jar stage-config args))
          fixture-dirs (->> (fs/glob "spec/fixtures" "**/case.yaml")
                            (map fs/parent)
                            (sort-by str))]
      (println "Tracing" (count fixture-dirs) "fixture directories + CLI edge paths...")
      ;; Help, version, schema export, and error paths
      (run! ["--help"])
      (run! ["verify" "--help"])
      (run! ["pin" "--help"])
      (run! ["synth" "--help"])
      (run! ["unknown-subcommand"])
      (run! ["verify" "--project" (str (fs/path tmp-root "nonexistent")) "--format" "json"])
      (run! ["verify" "--project" (str (fs/path tmp-root "nonexistent")) "--format" "human"])
      (run! ["verify" "--format" "invalid-format"])
      (let [schema-out (str (fs/path tmp-root "schemas"))]
        (run! ["schema" "export" "--out" schema-out])
        (run! ["schema" "export"]))

      ;; Exercise all spec/fixtures/
      (doseq [dir fixture-dirs]
        (exercise-fixture! run! tmp-root dir))

      ;; Exercise synth --check and --write paths on a scratch copy
      (let [synth-src (fs/path "spec/fixtures/synth/02-lock-stale")
            synth-work (fs/path tmp-root "synth-work")]
        (fs/copy-tree synth-src synth-work)
        (run! ["synth" "--project" (str synth-work) "--check" "--format" "json"])
        (run! ["synth" "--project" (str synth-work) "--check" "--format" "human"])
        (run! ["synth" "--project" (str synth-work) "--write" "--format" "json"
               "--cmd" "printf" "{\"text\":\"synthesized\"}\n"])
        (run! ["synth" "--project" (str synth-work) "--check" "--write"])))

    ;; Replace resources/META-INF/native-image cleanly, filtering Clojure
    ;; `*__init` reflection entries so GraalVM 25 does not eagerly initialize
    ;; namespace init classes outside `clojure.core/load`'s dynamic bindings
    ;; (for example `babashka.cli__init`'s top-level `(set! *warn-on-reflection* true)`).
    (fs/delete-tree target-config)
    (fs/create-dirs target-config)
    (doseq [f (sort-by str (fs/list-dir stage-config))]
      (when (fs/regular-file? f)
        (let [fname (fs/file-name f)
              dest (fs/path target-config fname)]
          (if (= "reachability-metadata.json" fname)
            (let [parsed (json/parse-string (slurp (str f)) true)
                  cleaned (update parsed :reflection
                                  (fn [entries]
                                    (vec (remove #(and (string? (:type %))
                                                       (str/ends-with? (:type %) "__init"))
                                                 entries))))]
              (spit (str dest) (str (json/generate-string cleaned {:pretty true}) "\n")))
            (fs/copy f dest {:replace-existing true})))))
    (println "Wrote GraalVM native-image metadata to" (str target-config))
    (finally
      (fs/delete-tree tmp-root))))
