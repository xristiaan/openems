# Scheduling simulator (command line)

Runs the EMS planning over quarter-hour profiles, with the same code as the Pi:
`io.openems.edge.scheduling.planning` (DP arbitration, battery and PV planning).
Not part of the Edge app.

```
.\gradlew.bat :io.openems.edge.scheduling.simulator:jar
java -jar io.openems.edge.scheduling.simulator/generated/io.openems.edge.scheduling.simulator.jar scenario.json [--out dir]
```

Writes `<scenario>.csv` (one row per quarter, `;`-separated) and `<scenario>.summary.json`
next to the scenario (or in `--out`), and prints the summary.

## How it works

Every quarter:

1. **Plan** the horizon (default 96 quarters) exactly as the DP Controller does, with what
   was known at that moment:
   - spot prices: day-ahead (tomorrow's known from 13:00 local), the rest at the fallback
     price; or `perfect`;
   - consumption: the average of the same quarter on the previous days (`previous-days`),
     or `perfect` / `flat`;
   - PV: `perfect` (the actual production) or `column` (`pvForecastW` per slot).
2. **Execute** only that quarter against the actual values: PV under the planned command
   limit, the battery in its planned mode picking up the actual residual (as the Battery
   Controller does in real time), within its C-rate and SoC band.
3. Carry the state (SoC, modes) on to the next quarter.

Two references run on the same profiles: **no battery** (and no curtailment) and
**self-consumption** (battery always ON). In both the car (if any) charges uncontrolled: full
power from plug-in until its target. The horizon shrinks at the end of the data, so
the last day is planned with less look-ahead.

## Scenario

Every setting has a default (the controllers' defaults); only `slots` is required.

```json
{
  "name": "example",
  "timeZone": "Europe/Amsterdam",
  "grid": { "importCapacityW": 17250, "exportCapacityW": 17250 },
  "tariff": {
    "buy":  { "spotFactor": 1, "addEurPerKwh": 0.02, "taxEurPerKwh": 0.1088, "vatPercent": 21 },
    "sell": { "spotFactor": 1, "addEurPerKwh": -0.02, "taxEurPerKwh": 0, "vatPercent": 0 },
    "priceKnowledge": "day-ahead",
    "fallbackSpotEurPerKwh": null
  },
  "planning": {
    "horizonSlots": 96, "maxRounds": 4, "convergenceThresholdFraction": 0.05,
    "loadForecast": "previous-days", "loadForecastDays": 7, "flatLoadW": 500,
    "pvForecast": "perfect", "replan": "every-slot", "replanHourLocal": 13
  },
  "battery": {
    "capacityWh": 10000, "initialSoc": 0.5,
    "socMinNormal": 0.1, "socMaxNormal": 0.9, "socMinSafe": 0.05, "socMaxSafe": 0.95,
    "cRateOnCharge": 0.5, "cRateOnDischarge": 0.5, "cRateBoostCharge": 0.5, "cRateBoostDischarge": 0.5,
    "cRateForcedCharge": 0.5, "cRateForcedDischarge": 0.5,
    "cRateForcedBoostCharge": 0.5, "cRateForcedBoostDischarge": 1.0,
    "chargeEfficiency": 0.95, "dischargeEfficiency": 0.95,
    "degradationCostEurPerKwh": 0.03, "degradationCostBoostMultiplier": 2.0,
    "gridCharging": true, "gridDischarge": true,
    "deviationCostEurPerKwhH": 0.20, "endOfHorizonValueFactor": 1.0
  },
  "pv": { "inverterRatedW": 4000, "pFracMin": 0.05, "pFracMax": 1.0, "curtailmentSupported": true },
  "ev": {
    "capacityWh": 60000, "phases": 3, "minCurrentA": 6, "maxCurrentA": 16, "voltageV": 230,
    "chargeEfficiency": 0.9, "chargeLimitSoc": 1.0, "taperSoc": 0.9,
    "deadlineMissedCostEurPerKwh": 0.5, "extraChargeValueFactor": 0.5, "minSlotsInMode": 2, "startCostEur": 0,
    "controlled": true,
    "sessions": [ { "arrive": "2026-12-01T17:00:00Z", "depart": "2026-12-02T06:30:00Z", "socAtArrival": 0.3, "targetSoc": 0.8 } ]
  },
  "heatPump": {
    "controlled": true, "copPoints": "7/35=4.0, 2/35=3.4, -7/35=2.6", "heatingCurve": "-10=45, 15=25",
    "tapSupplyC": 55, "boostOffsetK": 2, "maxHeatW": 6000, "heatPerK": 0.02,
    "defrost": { "factor": 0.9, "fromC": -5, "toC": 5 }, "startCostEur": 0.05,
    "hybrid": { "boilerHeatW": 24000, "efficiency": 0.9, "gasEurPerM3": 1.40, "kwhPerM3": 9.77,
                "control": "capacity", "switchTemperatureC": null },
    "zones": [ { "id": "house", "heatLossWPerK": 150, "capacityKwhPerK": 6, "gainsW": 0, "emitterW": 10000,
                 "minC": 12, "maxC": 24, "initialC": 19, "boostOffsetK": 1.5, "endOfHorizonFactor": 0.5,
                 "deviationCost": { "aBelow": 0.50, "bBelow": 0.50, "aAbove": 0.05, "bAbove": 0.05 },
                 "schedule": { "dayC": 20, "nightC": 18, "dayFrom": "07:00", "dayTo": "22:00",
                               "season": "all-year", "offSeasonC": 12 } } ]
  },
  "slots": [
    { "start": "2026-12-01T23:00:00Z", "loadW": 350, "pvW": 0, "spotEurPerKwh": 0.105, "pvForecastW": 0,
      "outdoorC": 4.5, "outdoorForecastC": 5.0 }
  ]
}
```

- Leave out `battery`, `pv` or `ev` for a site without one.
- `heatPump`: the heat pump (Heat-Pump Controller's planning) and the zones it heats, each a
  single-node Comfort Zone (heat loss `H`, capacity `C`, gains) planning its heat against the heat
  pump's heat price (electricity price / COP, or gas for a hybrid); the heat pump adds the heat up and
  converts it. `loadW` must then be without the heat pump, and every slot needs `outdoorC`
  (`outdoorForecastC` is what the planner knows, else the actual). The references heat with a plain
  thermostat (the schedule); the summary's `heatPump` block gives electricity, gas and the comfort
  deficit (degree hours below the schedule) of both. `season: "fixed"` heats only October-April;
  a schedule's `fromMonth` / `toMonth` (1-12, may wrap the year) heats only in those months, else
  at `offSeasonC` (a pool: May-September).
- A zone with `solarAreaM2` gets that many m² times the slot's `ghiWm2` (global irradiance) as
  gains: a pool's water surface times its absorptance. It enters as the sol-air temperature
  (outdoor + sun / H); the COP stays on the real outdoor temperature. `priority` (0 first): who
  gets heat first when the heat pump can't heat everything (a pool after the house).
  `countsComfort: false` keeps a zone out of the comfort deficit.
- `replan`: `every-slot` plans every quarter, like the DP Controller on the Pi. `daily` is an
  advice mode, much faster: it plans once a day at `replanHourLocal` (when the day-ahead prices
  are known) up to the end of the known prices, then executes that plan slot by slot, planning
  again only when a car arrives or leaves.
- `ev`: the car is planned (EV-Charging Controller's planning) only while a session is on; the
  planner knows the departure and target from plug-in. `controlled: false` charges it at full
  power from plug-in, as in the references. ON charges up to the target, BOOST beyond it (cheap
  energy). The summary's `ev` gives the energy charged and the shortfall at the departures.
- Grid trading: with `gridCharging` the planner may use GRID_CHARGE (charge from the grid to the
  top of the NORMAL band), with `gridDischarge` GRID_DISCHARGE (discharge to the bottom of the
  NORMAL band, into the grid as far as the site doesn't use it), both at the FORCED C-rates and
  executed as planned whatever the actual residual. Without them the battery only absorbs
  surplus and provides shortfall.
- `slots` must follow each other at a constant spacing, which is the slot length the planning
  uses: quarters like on the Pi, or hours for fast year simulations (`horizonSlots` then counts
  hours; EV `minSlotsInMode` too). With hour slots planned once a day a year takes about 10 s,
  for 3-5 % less saving than quarters planned every quarter (7207HS-23). `loadW` is the site's own consumption without
  battery and PV; `pvW` what PV could produce uncurtailed. An optional `loadPeakW` is the
  highest consumption within the slot (a sauna heating up for half an hour in an hour slot):
  the planning and the battery's charging keep that room free under `importCapacityW`, and
  the summary's `peakImportW` per strategy is the slot's grid power plus that peak, with
  `aboveCapacityHours` the hours in which it goes above `importCapacityW`.
- `days` (per strategy): the typical day per meteorological season (`winter`, `spring`, `summer`,
  `autumn`), per local hour: `useW` (base load + car + heat pump; `p50`, `p90`), `pvW` (`p50`,
  `p90`), `gridW` (`p10`, `p50`, `p90`, and `max` with the peak within the slot), `socPct` (`p10`,
  `p50`, `p90`; with a battery), and `days`, `useKwh`, `pvKwh`, `importKwh`, `exportKwh` (per day
  on average) and `aboveHours` (in the season).
- Prices: `(spot · spotFactor + add + tax) · (1 + vat/100)`, per quarter, no netting
  (saldering). Selling earns the market price without energy tax or VAT back: leave `tax`
  and `vat` of `sell` at 0 (the default). The Rekenmodule's feed-in modes map onto it:
  market minus a deduction = `spotFactor 1, add −x`; a percentage of the market price =
  `spotFactor p`; a fixed price = `spotFactor 0, add x`; terugleverkosten go into `add`.
- `fallbackSpotEurPerKwh: null` uses the average of the known prices in the horizon (the
  Pi uses its configured flat fallback price instead).

## Summary

`ems`, `referenceNoBattery` and `referenceSelfConsumption` each give import/export kWh,
peak import, energy cost, battery wear and the total; `savingVsNoBatteryEur` and
`savingVsSelfConsumptionEur` compare the totals. `planVsActualGridKwh` sums the gap between
the planned and the actual grid power: how much the forecasts were off.
