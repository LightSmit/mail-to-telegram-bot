# Interface stabilization

UI 3.0b retains the existing visual system and API contracts. Repeated cards no longer apply backdrop blur; navigation and choice panels retain lighter blur. Hidden star animations pause. Unchanged account snapshots retain their state reference. HTML mail measurement is coalesced per animation frame and uses body dimensions instead of the iframe viewport height. The sandbox and remote-image CSP remain unchanged.

Regression: run npm run build, npm run lint and node --experimental-strip-types --test tests/*.test.mjs from frontend. On Telegram iOS, Android and desktop, verify short and long HTML mail, wide tables, remote images, links, context actions, keyboard Escape and focus restoration, admin navigation, both themes, and background/resume. Compare actual performance using browser profiling; no runtime speedup is asserted without measurements.
