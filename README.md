# meal tracker++

Macros and the full amino acid profile of 1,123 foods, per 100 g, with a meal builder and a daily log. A static site with no account, and it works offline.

**Live:** https://tr4ined.github.io/food-tracker-dashboard/

![Searching the food library](docs/screenshot.png)

## What it does

Three tabs, one page.

**Food.** Search any food, brand or cut. The table stays hidden until you type. Each row gives kcal, protein, fat, carbs and leucine per 100 g. Where a food has more than one real version (raw or boiled, skin on or off, instant or regular oats), the switches sit on the row and the numbers change with them. Opening a row shows its full amino acid profile, all 18 amino acids.

**Meal.** Add foods and set grams. The tray totals kcal, protein and the nine essential amino acids, scores the meal against the FAO/WHO/UNU adult pattern, names the limiting amino acid, and tracks leucine against a 2.5 g per meal target. Meals can be saved and logged to the day.

**Today.** The day's totals and the meals logged to it.

**Burn.** What you burn, from fields rather than tables. Steps, a treadmill (speed, incline, time, with a grid of every combination at your weight that you can tap), rowers and bikes by average watts, and 16 workouts measured on a metabolic analyzer, scaled to your body weight. Each result can be added to today.

**Daily.** Your resting burn (Mifflin-St Jeor, or a measured number), plus what you have added from the Burn tab, plus about 10% of what you ate for digestion, against what you actually ate today. Every calorie figure is active calories: what the activity costs on top of resting.

The burn maths and the tested-workout numbers come from Stephen Olson's published calculator and his own metabolic testing (stephenolson.co/calculator-page); The maths and the test numbers are credited in the app's source comments.

## The data

1,123 foods built from USDA FoodData Central (SR Legacy and Foundation Foods). Every number is a measured value for that food and that preparation, per 100 g. Nothing is estimated or modelled.

Foods with several preparations keep each one as its own set of numbers on the same row, so you pick the version you are eating instead of reading an average across all of them.

## Offline and storage

The page is a plain static site with a service worker, so it installs to a home screen and keeps working with no connection after the first load. Saved meals and the day log live in the browser's local storage on that device. Nothing is sent to a server.

## What is in here

`index.html`, `app.js`, `style.css`, `sw.js`, `manifest.webmanifest`, `fonts/` and `icons/` are the built site, served by GitHub Pages from the root of `main`. `docs/` holds the screenshot above.

The source is not in this repository; what is published here is the build output. Each build stamps `app.js` and `style.css` with a hash of their own bytes, so a browser picks up a new version on the next load instead of running a stale copy.

## Fonts

Inter, Source Serif and Cormorant Garamond are bundled in `fonts/` and served from this site, so no request for a font leaves the page.
