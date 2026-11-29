# JSON Data Builder with LSP Support

A lightweight Kotlin/JVM project that lets you **craft and validate arbitrary JSON data** with the help of a **Language Server Protocol (LSP)**.

## What it does
- **Offline validation** using JSON Schema for structural checks.
- **Fast look‑ups & autocomplete** powered by Apache Lucene **FST** fragments (e.g. IDs, codes, any large reference list).
- **Multi‑step pipelines**: you can define a DAG of validation steps (e.g. *import entities → enrich data → apply rules → produce output*) where each step can overlay additional data without rebuilding the whole FST.
- **IDE integration**: works with any LSP client (IntelliJ LSP4IJ, VS Code, NeoVim, etc.) to provide real‑time diagnostics and fuzzy suggestions such as `S123`.

## Main modules
- `validator-core` – core logic, FST handling, overlay fragments, and pipeline validator.
- `validator-cli` – command‑line tools to build fragments and run validations (`validate`, `validate-workflow`).
- `validator-lsp` – tiny LSP server exposing diagnostics and completions.

## Quick start
```powershell
# Build and run tests
.\gradlew.bat test installDist

# Build FST fragments from sample data
.\validator-cli\build\install\validator-cli\bin\validator-cli.bat build-fragments

# Validate the full pipeline
.\validator-cli\build\install\validator-cli\bin\validator-cli.bat validate-workflow
```

## IDE setup (IntelliJ)
1. Install the **LSP4IJ** plugin.
2. Settings → Languages & Frameworks → Language Servers → Add a new server:
   - **Command**: `C:\\path\\to\\validator-lsp\\build\\install\\validator-lsp\\bin\\validator-lsp.bat`
   - **File pattern**: `*.json`
3. Restart the IDE and open any JSON file – you’ll get instant completions and diagnostics.
