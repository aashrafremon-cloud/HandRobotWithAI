# HANDSYNC AI — Implementation Plan

## Product approach

Build a client-side robotics control dashboard for human-to-robot hand motion replication. The user can use actual camera input and local MediaPipe landmark inference without a connected robot; a prominent Simulation Mode indicator distinguishes that path from physical hardware. Camera/model errors, missing hands, permission denial, and hardware connectivity are explicit states rather than fabricated tracking output.

## Implementation and module structure

- `src/main.tsx`, `src/App.tsx`: application bootstrap, shared state, route selection and navigation for Dashboard, Live Tracking, Simulation, Hardware, Manual Control, Calibration and Settings.
- `src/components/`: reusable shell, status badges, finger controls, telemetry, and safety confirmation surfaces.
- `src/tracking/`: MediaPipe Tasks Vision initialization, webcam lifecycle, 21-landmark drawing, joint/angle feature extraction and smoothed normalized finger controls.
- `src/robot/`: Three.js articulated five-finger hand visualization synchronized to target finger values.
- `src/hardware/`: transport interface and independent Web Bluetooth and WebSocket implementations. JSON commands are validated, clamped to calibrated ranges, smoothed, rate-limited and deduplicated.
- `src/state/`: calibration/settings persistence and control mode state. Physical control starts disabled and transmission requires explicit connection and enablement. Disconnect, camera loss and emergency stop block further motion commands.
- `public/manus-routes.json`: page route inventory.

## Behavior and constraints

The main dashboard is a responsive dark laboratory console with camera preview and overlay, a 3D hand, and five per-finger readouts. A single-page route shell exposes the requested specialized workspaces. Manual sliders independently set target positions. Calibration captures open/closed reference poses and stores per-finger ranges locally. Settings expose sensitivity, limits, transmission rate, endpoint/protocol and safe-on-loss behavior.

Tracking uses MediaPipe Tasks Vision in the browser with the 21 landmark results and connection graph. Finger curl is derived from joint geometry, normalized through calibration, and mapped to servo-compatible degrees. Camera startup requires browser permission and a secure context. Model/network initialization failure remains visible; no mock results are emitted.

The 3D visualization uses articulated finger segments with independent motion. Hardware integration supports opt-in Web Bluetooth with configurable service/characteristic UUIDs and WebSocket with a configurable URL. Since ESP32 firmware protocols and BLE UUIDs vary, the interface makes these configurable and does not claim compatibility until connected. The Web Bluetooth API is browser-dependent. There is no server or durable cloud store; preferences/calibration are saved in local browser storage.

## Design

- **Design movement:** restrained futuristic robotics research lab console, using the visual direction from the supplied brief.
- **Core principles:** telemetry first; explicit and honest system states; interaction controls placed near their feedback; safe defaults.
- **Color philosophy:** near-black navy surfaces support long monitoring sessions; cool cyan/blue denote active analysis and motion; amber and red are reserved for caution, failure and stop.
- **Layout paradigm:** instrument-console composition: persistent left rail, wide camera/simulation work surface, contextual right-side finger telemetry; panels collapse for smaller screens.
- **Signature elements:** cyan landmark traces; segmented status indicators; fine technical separators and subtle grid texture.
- **Interaction philosophy:** immediate feedback for reversible controls, deliberate arming for hardware, confirmation and an always-visible emergency stop.
- **Animation:** subtle status pulse and smooth robotic joint interpolation; reduced-motion preference respected; no animation implies undetected tracking.
- **Typography:** clean sans-serif UI paired with a restrained monospaced face for telemetry and numeric values; strong hierarchy between section titles, measurements and helper text.
- **Brand essence:** a practical, safety-first bridge from human movement to robotics; precise, calm, capable.
- **Brand voice:** concise engineering language. Examples: “Camera ready. Start tracking to begin.” “Simulation active · physical output disarmed.”
- **Wordmark & logo:** HANDSYNC wordmark paired with a compact five-node articulated hand trace.
- **Signature brand color:** electric cyan, used for verified live signals and primary focus.

## Build and serving

Use React, TypeScript, Vite and Tailwind CSS. Use MediaPipe Tasks Vision for local hand inference and Three.js/React Three Fiber for the robot model. Pin the package manager and document package lifecycle permissions before installation. The Vite development server will use the project runtime port 3000 and be started through the managed WebDev runtime declaration. No backend resources are enabled.
