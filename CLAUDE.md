# Evalryx Java SDK — agent guide

`com.evalryx:evalryx-java`: records LLM calls for Evalryx Spend (`Tracker`, `Call`) and asks for
customer admission. Usage: `README.md`. Check: `mvn verify`.

- The backend (`../evalryx-backend`) owns every shape: mirror `spend/CallParser` fields; never invent
  fields here. Keep parity with the Python (`../evalryx-sdk`) and TypeScript (`../evalryx-sdk-js`) SDKs.
- Never send prompt or completion text. `Tracker.track` must never throw or wait for the network.
- Java 17, no runtime dependencies (the JSON codec is in `Json`).
