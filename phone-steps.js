/* phone-steps.js — lets the Android app hand its Health Connect data to the dashboard.
 *
 * Loaded by index.html. In a normal browser nothing here runs: the page only
 * ever sees window.AndroidSteps inside the app. Today's steps and today's
 * workouts are written into the same day log the Burn tab writes to, so the
 * Daily tab counts them like any other activity, and no server is involved.
 */
(function () {
    'use strict';

    var BURNS = 'food-burns.v1';
    var DAYS = 'food-days.v1';
    var SET_ASIDE = 'food-days.set-aside';
    var PROFILE = 'food-burn-profile.v1';
    var STEPS_MARK = 'phone-steps';
    var SESSION_MARK = 'phone-exercise';
    var FOOD_MARK = 'phone-mfp';
    var KEEP_DAYS = 14;
    var RELOAD_GAP = 4000;
    var lastReload = 0;
    var pendingReload = false;

    var mounted = false;

    function pad(n) {
        return n < 10 ? '0' + n : String(n);
    }

    function dayKey(d) {
        return d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate());
    }

    function readJson(key, fallback) {
        try {
            var raw = window.localStorage.getItem(key);
            if (!raw) return fallback;
            var value = JSON.parse(raw);
            return value == null ? fallback : value;
        } catch (e) {
            return fallback;
        }
    }

    function writeJson(key, value) {
        try {
            window.localStorage.setItem(key, JSON.stringify(value));
            return true;
        } catch (e) {
            return false;
        }
    }

    function weightLb(profile) {
        if (!profile) return NaN;
        var raw = profile.weight == null ? '' : profile.weight;
        var weight = parseFloat(String(raw).replace(',', '.'));
        if (!isFinite(weight) || weight <= 0) return NaN;
        return profile.unit === 'kg' ? weight * 2.20462 : weight;
    }

    /* The Burn tab's own steps figure: 2.74 kcal per kg of body weight per
       10,000 steps, from Weyand and colleagues (2010). */
    function kcalForSteps(steps, lb) {
        return Math.round((2.74 * steps * (lb / 2.20462)) / 8368);
    }

    function number(value) {
        return Number(value).toLocaleString('en-US');
    }

    /* "8,000 steps" is the name the Burn tab gives an entry it added itself. */
    function isTypedSteps(entry) {
        return typeof entry.name === 'string' && /^[\d,.]+\s*steps$/i.test(entry.name.trim());
    }

    function writeDay(payload) {
        if (!payload || payload.status !== 'ok') return false;

        var today = dayKey(new Date());
        if (payload.date && payload.date !== today) return false;

        /* The dashboard's own default body weight, used until one is set on the
           Burn tab, so the first day is not skipped. */
        var lb = weightLb(readJson(PROFILE, null));
        if (!isFinite(lb)) lb = 150;

        /* The step number is Health Connect's own total, unmodified: it is what
           he sees in Health Connect and what he expects here. The double count
           is handled on the energy side instead, by not paying the walking
           rate for the steps that fall inside a workout. */
        var total = Math.round(Number(payload.steps) || 0);
        var inWorkouts = Math.round(Number(payload.workoutSteps) || 0);
        var counted = total;
        var stepKcal = kcalForSteps(Math.max(0, total - inWorkouts), lb);

        var burns = readJson(BURNS, []);
        if (!Array.isArray(burns)) burns = [];

        var day = null;
        var i;
        for (i = 0; i < burns.length; i += 1) {
            if (burns[i] && burns[i].date === today) day = burns[i];
        }
        var entries = day && Array.isArray(day.entries) ? day.entries : [];

        var previousSteps = null;
        for (i = 0; i < entries.length; i += 1) {
            if (entries[i] && entries[i].auto === STEPS_MARK) previousSteps = entries[i];
        }

        /* Keep what was put there by hand, drop everything the phone owns. */
        var kept = entries.filter(function (entry) {
            if (!entry) return false;
            if (entry.auto === STEPS_MARK || entry.auto === SESSION_MARK) return false;
            return !isTypedSteps(entry);
        });

        if (counted > 0) {
            var kcal = stepKcal;
            if (previousSteps && Math.round(Number(previousSteps.stepCount)) === counted && Number(previousSteps.kcal) === kcal) {
                /* Same count as last time: keep the entry as it is, so nothing
                   is rewritten and the page is not reloaded for nothing. */
                kept.push(previousSteps);
            } else {
                kept.push({
                    name: number(counted) + ' steps from Samsung Health',
                    kcal: kcal,
                    stepCount: counted,
                    at: payload.syncedAt || new Date().toISOString(),
                    auto: STEPS_MARK
                });
            }
        }

        var sessions = payload.sessions;
        if (Array.isArray(sessions)) {
            sessions.forEach(function (session) {
                var burned = Math.round(Number(session.kcal) || 0);
                if (burned <= 0) return;
                var minutes = Math.round(Number(session.minutes) || 0);
                var label = String(session.type || 'Workout');
                if (minutes > 0) label += ' \u00b7 ' + minutes + ' min';
                var entry = {
                    name: label,
                    kcal: burned,
                    at: session.start || new Date().toISOString(),
                    auto: SESSION_MARK,
                    sessionId: session.id || label
                };
                /* The steps inside the session travel with it, so the Burn
                   tab's own line can show the arithmetic: the headline stays
                   the Health Connect total, and the steps inside the workout
                   stop paying the walking rate. */
                var inside = Math.round(Number(session.steps) || 0);
                if (inside > 0) entry.steps = inside;
                kept.push(entry);
            });
        }

        kept.sort(function (a, b) {
            return String(a.at) < String(b.at) ? -1 : 1;
        });

        var others = burns.filter(function (b) {
            return b && b.date !== today;
        });
        var next = [{ date: today, entries: kept }]
            .concat(others)
            .sort(function (a, b) {
                return a.date < b.date ? 1 : -1;
            })
            .slice(0, KEEP_DAYS);

        if (JSON.stringify(readJson(BURNS, [])) === JSON.stringify(next)) return false;
        return writeJson(BURNS, next);
    }

    /* Food another app has already logged for today (MyFitnessPal, through
       Health Connect). It becomes the day's intake, and anything logged by
       hand in the app for that day steps aside so the two cannot both count:
       it is kept in its own key and put back if the phone stops reporting. */
    function writeIntake(payload) {
        if (!payload || payload.status !== 'ok') return false;

        var today = dayKey(new Date());
        var meals = Array.isArray(payload.meals)
            ? payload.meals.filter(function (m) {
                  return m && Number(m.kcal) > 0;
              })
            : [];

        var days = readJson(DAYS, []);
        if (!Array.isArray(days)) days = [];
        var stash = readJson(SET_ASIDE, {});
        if (!stash || typeof stash !== 'object' || Array.isArray(stash)) stash = {};

        var day = null;
        var i;
        for (i = 0; i < days.length; i += 1) {
            if (days[i] && days[i].date === today) day = days[i];
        }
        var entries = day && Array.isArray(day.entries) ? day.entries : [];

        var hadFood = false;
        var theirs = [];
        for (i = 0; i < entries.length; i += 1) {
            var entry = entries[i];
            if (!entry) continue;
            if (entry.auto === FOOD_MARK) hadFood = true;
            else theirs.push(entry);
        }

        if (meals.length === 0 && !stash[today] && !hadFood) return false;

        var next = [];
        if (meals.length > 0) {
            if (theirs.length > 0) {
                stash[today] = theirs;
                theirs = [];
            }
            meals.forEach(function (meal) {
                var protein = Number(meal.protein) || 0;
                next.push({
                    name: String(meal.meal || 'Food') + ' \u00b7 MyFitnessPal',
                    kcal: Math.round(Number(meal.kcal) || 0),
                    protein: Math.round(protein * 10) / 10,
                    leu: 0,
                    leuEst: Math.round(protein * 0.08 * 100) / 100,
                    at: meal.at || new Date().toISOString(),
                    auto: FOOD_MARK,
                    mfpId: meal.id || ''
                });
            });
        } else if (stash[today]) {
            next = stash[today];
            delete stash[today];
        }

        next = next.concat(theirs);
        next.sort(function (a, b) {
            return String(a.at) < String(b.at) ? -1 : 1;
        });

        var others = days.filter(function (d) {
            return d && d.date !== today;
        });
        var updated = [{ date: today, entries: next }].concat(others).sort(function (a, b) {
            return a.date < b.date ? 1 : -1;
        });

        if (
            JSON.stringify(readJson(DAYS, [])) === JSON.stringify(updated) &&
            JSON.stringify(readJson(SET_ASIDE, {})) === JSON.stringify(stash)
        ) {
            return false;
        }
        writeJson(SET_ASIDE, stash);
        return writeJson(DAYS, updated);
    }

    /* The page reads the day log once, when it draws itself, so a change made
       after that has to be picked up by drawing it again. The write is
       idempotent, so a reload cannot start a loop; the gap only stops a burst
       of reloads within a second or two of each other. */
    function reloadOnce() {
        var now = Date.now();
        var wait = RELOAD_GAP - (now - lastReload);
        if (wait > 0) {
            if (pendingReload) return;
            pendingReload = true;
            window.setTimeout(function () {
                pendingReload = false;
                lastReload = Date.now();
                window.location.reload();
            }, wait);
            return;
        }
        lastReload = now;
        window.location.reload();
    }

    /* The Burn tab's "Steps today" field, so its own figure is the phone's
       count rather than whatever was typed last. A React input only takes a
       new value through the native setter, then an input event. */
    function prefillBurn(steps) {
        if (mounted === false) return;
        try {
            var inputs = document.querySelectorAll('input[type="text"], input:not([type])');
            for (var i = 0; i < inputs.length; i += 1) {
                var input = inputs[i];
                var field = input.parentElement;
                var label = field ? field.textContent : '';
                if (!/steps today/i.test(label || '')) continue;
                if (input === document.activeElement) return;
                if (input.value === String(steps)) return;
                var setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value');
                if (!setter || !setter.set) return;
                setter.set.call(input, String(steps));
                input.dispatchEvent(new Event('input', { bubbles: true }));
                return;
            }
        } catch (e) {
            /* the field is a nicety, never a requirement */
        }
    }

    function apply(payload) {
        var changedDay = writeDay(payload);
        var changedFood = writeIntake(payload);
        var changed = changedDay || changedFood;
        /* The page has already drawn itself from the old day log, so it has to
           read it again. Before the page is up there is nothing to redo. */
        if (changed && mounted) {
            reloadOnce();
            return changed;
        }
        if (payload && payload.status === 'ok') prefillBurn(Math.round(Number(payload.steps)) || 0);
        return changed;
    }

    window.PhoneSteps = { provide: apply };

    function fromApp() {
        try {
            if (!window.AndroidSteps || typeof window.AndroidSteps.getSteps !== 'function') return null;
            var raw = window.AndroidSteps.getSteps();
            return raw ? JSON.parse(raw) : null;
        } catch (e) {
            return null;
        }
    }

    var initial = fromApp();
    if (initial) apply(initial);

    function prefillFromApp() {
        var now = fromApp();
        if (now && now.status === 'ok') prefillBurn(Math.round(Number(now.steps)) || 0);
    }

    document.addEventListener('DOMContentLoaded', function () {
        mounted = true;
        /* The page draws itself a moment after this fires, so try again. */
        prefillFromApp();
        [250, 900, 2000].forEach(function (delay) {
            window.setTimeout(prefillFromApp, delay);
        });
    });
})();
