package org.telegram.utils.proxy.lists;

import java.util.ArrayList;
import java.util.List;

/** Result of parsing one list document (SPEC §4). Plain data, filled by {@link ListDocumentParser}. */
public final class ListDocument {

    public enum Format { TEXT, BASE64, JSON }

    /** List-level meta (SPEC §4.3). Null / empty means "not given". */
    public static final class Meta {
        public String title;
        public Integer updateIntervalHours;
        public String channel;
        public String supportUrl;
        public String webPageUrl;
        public String announce;
        public Long expireAt;
        public String testedFrom;
        public String reportBot;
        public final List<Related> related = new ArrayList<>();
        public final List<String> mirrors = new ArrayList<>();
        public Long audienceUsers;
        public Long audienceActive7d;
        public Long audienceAsOf;
        public String promoteBot;
        /** SPEC §5.7 (v2.4): a personal, per-user URL that must never be shared or mirrored. */
        public boolean personal;
        public Integer version;
    }

    public static final class Related {
        public final String title;
        public final String url;

        public Related(String title, String url) {
            this.title = title;
            this.url = url;
        }
    }

    /** SPEC §11.3 */
    public static final class Placement {
        public final int rank;
        public final long from;
        public final long until;
        public final String sponsor; // claim, may be null

        public Placement(int rank, long from, long until, String sponsor) {
            this.rank = rank;
            this.from = from;
            this.until = until;
            this.sponsor = sponsor;
        }
    }

    public static final class Entry {
        public final ProxyLink link;
        public String country;     // ISO 3166-1 alpha-2, upper case
        public Double uptime;      // curator-reported, 0..1
        public Integer checks;     // curator-reported
        public Integer rttMs;      // curator-reported
        public Long testedAt;      // curator-reported, unix seconds
        public Placement placement;
        public int position;

        public Entry(ProxyLink link) {
            this.link = link;
        }

        public String identity() {
            return link.identity();
        }
    }

    public final Meta meta = new Meta();
    public final List<Entry> entries = new ArrayList<>();
    public Format format = Format.TEXT;
    /** Lines or JSON items that looked like data but were not valid proxies. */
    public int skippedInvalid;
    /** Valid-looking entries rejected by the IP-literal policy (SPEC §5.2). */
    public int filteredUnsafe;
    /** More than {@link Limits#MAX_ENTRIES_PER_LIST} valid entries were offered. */
    public boolean truncated;
    /** The body started like JSON but was not valid JSON. */
    public boolean invalidJson;

    /** SPEC §5.3: a document with no valid entries must not change the stored list. */
    public boolean isUsable() {
        return !entries.isEmpty();
    }
}
