/*
 * Copyright (C) 2026 GraphiumOS
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.providers.calendar;

import static android.ext.calscopes.CalendarScope.TYPE_CALENDAR;
import static android.ext.calscopes.CalendarScope.TYPE_EVENT;

import android.content.ContentUris;
import android.content.Context;
import android.content.pm.GosPackageState;
import android.database.Cursor;
import android.ext.calscopes.CalendarScope;
import android.ext.calscopes.CalendarScopesApi;
import android.ext.calscopes.CalendarScopesStorage;
import android.net.Uri;
import android.os.Bundle;
import android.provider.BaseColumns;
import android.provider.CalendarContract.Calendars;
import android.provider.CalendarContract.Events;
import android.provider.CalendarContract.Instances;
import android.text.TextUtils;
import android.text.format.DateUtils;

import java.util.ArrayList;
import java.util.concurrent.TimeUnit;

// Helper methods for the Calendar Scopes UI in PermissionController. All methods are called with
// cleared calling identity, after the caller was checked to be PermissionController.
class CalendarScopesUiHelper {
    private static final int MAX_UPCOMING_EVENTS = 200;

    private static final String[] CALENDAR_PROJECTION = {
            Calendars._ID,
            Calendars.CALENDAR_DISPLAY_NAME,
            Calendars.ACCOUNT_NAME,
    };

    private static final String[] EVENT_PROJECTION = {
            Events._ID,
            Events.TITLE,
            Events.DTSTART,
            Events.ALL_DAY,
            Events.CALENDAR_DISPLAY_NAME,
    };

    static Bundle getAppScopesViewModel(ScopedCalendarProvider p, String packageName) {
        Context ctx = p.requireContext();
        CalendarScopesStorage scopes = CalendarScopesStorage
                .deserialize(GosPackageState.get(packageName, ctx.getUser()));

        var result = new Bundle();
        for (int type = 0; type < CalendarScope.TYPE_COUNT; ++type) {
            long[] ids = scopes.getIds(type);
            var list = new ArrayList<CalendarScope>(ids.length);
            for (long id : ids) {
                CalendarScope scope = switch (type) {
                    case TYPE_CALENDAR -> getCalendarScope(p, id);
                    case TYPE_EVENT -> getEventScope(p, id);
                    default -> throw new IllegalStateException();
                };
                // title == null means that the item was deleted, UI shows it as a missing item
                list.add(scope != null ? scope : new CalendarScope(type, id, null, null));
            }
            if (!list.isEmpty()) {
                result.putParcelableArrayList(Integer.toString(type), list);
            }
        }
        return result;
    }

    static Bundle getCalendars(ScopedCalendarProvider p) {
        var list = new ArrayList<CalendarScope>();
        try (Cursor c = p.calendarProvider().query(Calendars.CONTENT_URI, CALENDAR_PROJECTION,
                null, null, Calendars.CALENDAR_DISPLAY_NAME)) {
            if (c != null) {
                // called directly, not through Binder, cursor position might have been moved
                c.moveToPosition(-1);
                while (c.moveToNext()) {
                    list.add(calendarScopeFromCursor(c));
                }
            }
        }
        var res = new Bundle();
        res.putParcelableArrayList(CalendarScopesApi.KEY_RESULT, list);
        return res;
    }

    /** Events from a week ago to 3 months ahead, one entry per event. */
    static Bundle getUpcomingEvents(ScopedCalendarProvider p) {
        long now = System.currentTimeMillis();
        long begin = now - TimeUnit.DAYS.toMillis(7);
        long end = now + TimeUnit.DAYS.toMillis(90);
        Uri.Builder b = Instances.CONTENT_URI.buildUpon();
        ContentUris.appendId(b, begin);
        ContentUris.appendId(b, end);

        String[] proj = { Instances.EVENT_ID };
        var eventIds = new ArrayList<Long>();
        try (Cursor c = p.calendarProvider().query(b.build(), proj, null, null,
                Instances.BEGIN + " ASC")) {
            if (c != null) {
                c.moveToPosition(-1);
                while (c.moveToNext() && eventIds.size() < MAX_UPCOMING_EVENTS) {
                    long id = c.getLong(0);
                    if (!eventIds.contains(id)) {
                        eventIds.add(id);
                    }
                }
            }
        }

        var list = new ArrayList<CalendarScope>(eventIds.size());
        for (long id : eventIds) {
            CalendarScope scope = getEventScope(p, id);
            if (scope != null) {
                list.add(scope);
            }
        }
        var res = new Bundle();
        res.putParcelableArrayList(CalendarScopesApi.KEY_RESULT, list);
        return res;
    }

    private static CalendarScope getCalendarScope(ScopedCalendarProvider p, long id) {
        String sel = BaseColumns._ID + "=" + id;
        try (Cursor c = p.calendarProvider().query(Calendars.CONTENT_URI, CALENDAR_PROJECTION,
                sel, null, null)) {
            if (c != null && c.moveToFirst()) {
                return calendarScopeFromCursor(c);
            }
        }
        return null;
    }

    private static CalendarScope calendarScopeFromCursor(Cursor c) {
        long id = c.getLong(0);
        String name = c.getString(1);
        String account = c.getString(2);
        return new CalendarScope(TYPE_CALENDAR, id, name != null ? name : "", account);
    }

    private static CalendarScope getEventScope(ScopedCalendarProvider p, long id) {
        String sel = BaseColumns._ID + "=" + id;
        try (Cursor c = p.calendarProvider().query(Events.CONTENT_URI, EVENT_PROJECTION, sel,
                null, null)) {
            if (c != null && c.moveToFirst()) {
                Context ctx = p.requireContext();
                String title = c.getString(1);
                long start = c.getLong(2);
                boolean allDay = c.getInt(3) != 0;
                String calendar = c.getString(4);

                int flags = DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_ABBREV_ALL;
                if (allDay) {
                    flags |= DateUtils.FORMAT_UTC;
                } else {
                    flags |= DateUtils.FORMAT_SHOW_TIME;
                }
                String date = DateUtils.formatDateTime(ctx, start, flags);
                String summary = TextUtils.isEmpty(calendar) ? date : date + " · " + calendar;
                if (TextUtils.isEmpty(title)) {
                    title = ctx.getString(R.string.calscopes_untitled_event);
                }
                return new CalendarScope(TYPE_EVENT, id, title, summary);
            }
        }
        return null;
    }
}
