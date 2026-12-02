#!/usr/bin/env bash
# External Spring project for the stage 2 and 3 benches (code index, service analysis, generated tests).
# The commit is pinned: the reference questions in testdata/eval/petclinic-questions.tsv were written against it.
set -euo pipefail
cd "$(dirname "$0")"
DIR=external/spring-petclinic-microservices
COMMIT=81152fa10d1c2ba4ec5fdf2ede021a284b200726
if [ ! -d "$DIR/.git" ]; then
  git clone --quiet https://github.com/spring-petclinic/spring-petclinic-microservices.git "$DIR"
fi
git -C "$DIR" fetch --quiet --depth 1 origin "$COMMIT" 2>/dev/null || true
git -C "$DIR" checkout --quiet "$COMMIT"
echo "Spring PetClinic Microservices: $DIR @ ${COMMIT:0:7}"
