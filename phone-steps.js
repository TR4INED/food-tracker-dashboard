/* phone-steps.js — lets the Android app hand its step count to the dashboard.
 *
 * Loaded by index.html. In a normal browser nothing here runs: the page only
 * ever sees window.AndroidSteps inside the app. The steps are written into the
 * same day log the Burn tab writes to, so the Daily tab counts them like any
 * other activity, and no server is involved.
 */
(function () {
    'use strict';

    var BURNS = 'food-burns.v1';
    var PROFILE = 'food-burn-profile.v1';
    var MARK = 'phone-steps';
    var KEEP_DAYS = 14;
    var RELOADS = 'phone-steps.reloads';
    var MAX_RELOADS = 6;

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

    function number(steps) {
        return Number(steps).toLocaleString('en-US');
    }

    /* "8,000 steps" is the name the Burn tab gives an entry it added itself. */
    function isTypedSteps(entry) {
        return typeof entry.name === 'string' && /^[\d,.]+\s*steps$/i.test(entry.name.trim());
    }

    function writeSteps(payload) {
        if (!payload || payload.status !== 'ok') return false;

        var steps = Math.round(Number(payload.steps));
        if (!isFinite(steps) || steps <= 0) return false;

        var today = dayKey(new Date());
        if (payload.date && payload.date !== today) return false;

        /* The dashboard's own default body weight, used until one is set on the
           Burn tab, so the first day is not skipped. */
        var lb = weightLb(readJson(PROFILE, null));
        if (!isFinite(lb)) lb = 150;

        var burns = readJson(BURNS, []);
        if (!Array.isArray(burns)) burns = [];

        var day = null;
        var i;
        for (i = 0; i < burns.length; i += 1) {
            if (burns[i] && burns[i].date === today) day = burns[i];
        }
        var entries = day && Array.isArray(day.entries) ? day.entries : [];

        var mine = null;
        for (i = 0; i < entries.length; i += 1) {
            if (entries[i] && entries[i].auto === MARK) mine = entries[i];
        }

        var kept = entries.filter(function (entry) {
            if (!entry) return false;
            if (entry.auto === MARK) return false;
            return !isTypedSteps(entry);
        });

        var kcal = kcalForSteps(steps, lb);
        if (mine && Math.round(Number(mine.stepCount)) === steps && Number(mine.kcal) === kcal) {
            /* Same count as last time: keep the entry as it is, so nothing is
               rewritten and the page is not reloaded for nothing. */
            kept.push(mine);
        } else {
            kept.push({
                name: number(steps) + ' steps from Samsung Health',
                kcal: kcal,
                stepCount: steps,
                at: payload.syncedAt || new Date().toISOString(),
                auto: MARK
            });
        }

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

    function reloadOnce() {
        var count = 0;
        try {
            count = parseInt(window.sessionStorage.getItem(RELOADS) || '0', 10) || 0;
        } catch (e) {
            count = 0;
        }
        if (count >= MAX_RELOADS) return;
        try {
            window.sessionStorage.setItem(RELOADS, String(count + 1));
        } catch (e) {
            /* nothing to do */
        }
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
        var changed = writeSteps(payload);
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
