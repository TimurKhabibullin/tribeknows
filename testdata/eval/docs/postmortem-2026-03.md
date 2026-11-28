# Postmortem: checkout outage on 14 March 2026

## Summary

On 14 March 2026 customers could not complete checkout for 47 minutes, from 19:12 to 19:59 Moscow time. About 3,100 orders failed. The incident was classified as SEV-1.

## Root cause

A configuration change reduced the connection pool of the payments service from 50 to 5 connections. Under evening load all connections were busy, requests to PayFlow timed out, and the gateway returned HTTP 503 to the frontend. The change had been approved without load testing because it was considered a cleanup.

## Detection

The alert on checkout error rate fired 6 minutes after the start of the incident. The on-call engineer first suspected PayFlow itself and spent 20 minutes contacting the bank's support before checking the service metrics.

## Resolution

The connection pool size was restored to 50 and the payments pods were restarted. Failed orders were retried by the support team using the reconciliation job.

## Action items

- Add an alert on connection pool saturation above 80% for the payments service.
- Require load testing for changes to pool sizes and timeouts.
- Update the on-call runbook: check service metrics before contacting external providers.
- Add the PayFlow status page to the on-call dashboard.
