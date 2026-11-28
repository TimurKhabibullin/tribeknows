# Deployment Guide

## Environments

We run three environments: `dev`, `staging` and `prod`. Every merge to `main` is deployed to `dev` automatically. Staging deployments happen on release tags, and production deployments require manual approval from the service owner in the release pipeline.

## Release process

Releases are cut every Tuesday. The release manager creates a tag `release-YYYY.MM.DD`, which triggers the build of Docker images and their promotion to staging. After the smoke tests pass on staging, the release can be promoted to production between 10:00 and 16:00 Moscow time from Monday to Thursday. Friday deployments to production are forbidden except for hotfixes.

## Kubernetes

Services run in Kubernetes with Helm charts stored in the `deploy/` folder of each repository. Every service must define readiness and liveness probes on `/actuator/health/readiness` and `/actuator/health/liveness`. CPU requests start at 250m and memory requests at 512Mi; limits are set to twice the requests.

## Rolling updates and rollback

Deployments use rolling updates with `maxUnavailable: 0` and `maxSurge: 1`. If error rates in Grafana exceed 2% within 15 minutes after a release, the on-call engineer rolls back with `helm rollback <release> <revision>`. Database migrations must be backward compatible so that the previous version keeps working after a rollback.

## Configuration and secrets

Configuration lives in `application.yaml` with environment-specific overrides in Helm values. Secrets are never stored in Git: they are read from HashiCorp Vault through the Vault Agent sidecar, which renders them to `/vault/secrets`.

## Feature flags

New behaviour that is risky or incomplete is shipped behind a feature flag in Unleash. Flags are created per environment and must be removed from the code within two releases after full rollout.
