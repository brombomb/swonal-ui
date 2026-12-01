# Tonal V1 Flywheel feasibility

During a solo workout with a SkiErg movement and Standard resistance, **Start intervals** runs six 30-second work intervals with 30 seconds of rest between rounds. Pause, resume, and reset act only on the timer. Check the final work interval ends at 5:30 of unpaused time. Controller validation below still applies to Flywheel resistance.

The Aero or SkiErg workout and the Flywheel resistance behavior are separate milestones. This draft tracks hardware acceptance for the resistance mode. The workout can continue to use a standard resistance movement while the mode is evaluated.

Offline review found outgoing and incoming Flywheel field references in two Android motor-service builds found on a Tonal V1. The connected USB controller family was independently identified. Android package versions and the USB product label leave the running controller firmware and mode acceptance open.

## Validation sequence

1. Capture a normal startup from a passive observer with visibility of the USB controller bus. Identify the running controller and firmware from a decoded announcement and keep the raw capture local. Confirm the USB address and inbound endpoint on the observing host.
2. Reproduce stale controller-status handling with a simulated live reader whose motor reports stop. Establish that stale status cannot confirm Weight Off or permit engagement. Validate fault and recovery behavior in simulation before a loaded trial.
3. Establish mode acknowledgment independently, then measure force on both handles on a supervised bench fixture during controlled slow and fast pulls, returns, and Weight Off. Agree calibrated limits and measurement coverage before collecting data. Include loss of fresh controller telemetry and release behavior.
4. Once these checks pass, design a two-handle SkiErg workout around the verified behavior. Define cadence and interval metrics only after confirming which controller signals can support them.

- [ ] Verified running controller and firmware identity
- [ ] Simulated stale-status regression passes
- [ ] Verified mode acknowledgment
- [ ] Calibrated pull, return, and Weight Off measurements pass fixture limits
- [ ] Verified controlled release on loss of fresh telemetry

A synthetic evaluator already exercises failure cases offline. This draft carries the acceptance criteria for physical validation.
