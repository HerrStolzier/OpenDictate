# Checks

```bash
swift format lint --strict --configuration .swift-format --recursive Sources Tests Package.swift
swift test -Xswiftc -warnings-as-errors
PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s scripts/tests -p 'test_*.py' -v
git diff --check
```

## Visual check of a changed surface

Verify light (`Papier`) and dark (`Nacht`) screenshots against `design/brand.md`.

## Developer ID release candidate

See `scripts/build-app.sh` and `scripts/package-release-app.sh`.

## Windows snapshot checks

See `windows/scripts/check.ps1`.

## iOS app

See `scripts/ci/check-ios-prototype.sh`.

## Workflow and secret checks

```bash
bash scripts/ci/check-workflows.sh
bash scripts/ci/scan-secrets.sh [base-commit] [head-commit]
```

## Apple Terminal

Clipboard fallback for multiline text; test only single-line harmless input without submitting.
