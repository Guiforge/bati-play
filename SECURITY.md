# Security

## Reporting

Email **<contact@getbati.app>**. Please do not open a public issue for a security problem.

There is no bounty and no formal SLA (this is a personal project), but a report will be read and
answered.

## What this module does with data

It talks to Google Play on the device, through Google's own libraries, and to nothing else: no
network call of its own, no storage, no logging of purchase tokens. A purchase token is returned
to the app, which hands it back to acknowledge the purchase. Bati has no backend and sends nothing
about a purchase anywhere; see the
[SECURITY.md of Guiforge/bati](https://github.com/Guiforge/bati/blob/main/SECURITY.md).

A way for this module to send data off the device, or to report a purchase that was not made, is
worth telling me about.
