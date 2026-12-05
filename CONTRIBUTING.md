# Contributing

Issues and pull requests are welcome; so is a plain message to **<contact@getbati.app>**. The
project's general approach is that of [Guiforge/bati](https://github.com/Guiforge/bati/blob/main/CONTRIBUTING.md):
write down why, not what, and keep changes small.

## Before you push

```bash
prek install          # once: ktlint, detekt, gitleaks, zizmor and rumdl at commit
./scripts/ktlint.sh   # style (add --format to rewrite)
./scripts/detekt.sh   # static analysis, zero findings
```

CI runs the same, plus a compile of the module inside a checkout of Guiforge/bati.

## Sign your commits (DCO)

Every commit in a pull request carries a `Signed-off-by: Your Name <you@example.org>` line, which
`git commit -s` adds. It is the [Developer Certificate of Origin](https://developercertificate.org/):
you wrote the change, or have the right to submit it, under this repository's licence. A CI check
(`.github/workflows/dco.yml`) fails the pull request when a commit has none;
`git rebase --signoff main` fixes a branch after the fact. The maintainer's own commits and
Dependabot's are exempt (`.github/dco-maintainers.txt`).
