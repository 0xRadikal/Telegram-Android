package org.telegram.utils.proxy.lists;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Everything the feature stores next to Telegram's own proxy_list (which stays untouched, schema V3):
 * the lists, the many-to-many memberships with the provider's per-entry data, and per-proxy metadata.
 * Persisted by {@link StateCodec} under the preference key "proxy_lists_v1" (IMPLEMENTATION.md §5).
 * Fields ending in "At" are wall-clock milliseconds (R24: never SystemClock.elapsedRealtime, which restarts at boot);
 * fields ending in "Sec" are Unix seconds, exactly as the list document gives them (SPEC §4.3, §11.3).
 * Strings with a non-null default (sourceType, gate) must never be set to null: absent fields decode to the default.
 */
public final class ListsState {

    public static final class ListInfo {
        public String id;                    // stable local id; "my" is My Proxies
        public String title;                 // the user's own title, or null
        public String sourceType = "none";   // none | url | channel | invite
        public String sourceValue;           // URL, username, channel id or invite hash
        public String gate = "OPEN";         // MembershipGate.Gate name
        public int updateIntervalHours;      // the user's choice; 0 = from the list (FetchPolicy.intervalHours)
        public int updateIntervalMinutes;    // the user's choice in minutes (R140); 0 = not set: the hours above apply
        public boolean autoUpdate = true;    // R140: the user can turn automatic updates off (Update Now still works)
        public int metaUpdateIntervalHours;  // profile-update-interval of the last usable document; 0 = none
        public boolean autoSwitch = true;
        public boolean preferSponsored = true;
        public String etag;
        public String lastModified;
        public long lastUpdatedAt;
        public long lastAttemptAt;
        public String lastError;
        public int failStreak;
        public long retryNotBefore;          // server-requested earliest next fetch (Retry-After), wall clock; 0 = none
        // Cached meta of the last usable document (SPEC §4.3), shown while offline.
        public String providerTitle;
        public String providerChannel;
        public String announce;
        public String testedFrom;
        public String reportBot;
        public String promoteBot;
        public String supportUrl;
        public long expireAtSec;             // subscription-userinfo expire=, 0 = none
        public boolean personal;
        public boolean curatorVerified;      // the verdict of the last finished check (CuratorCheck), see below
        public long verifiedAt;              // when a check last verified the curator (wall clock)
        // M5, SPEC §7.2: the last check of the list's curator, the channel it names (profile-channel).
        public String curatorChannel;        // the channel that check was about: its verdict is shown only for it
        public String curatorUrl;            // and the list URL it was about (a changed link is checked again)
        public String curatorVerifiedBy;     // "about", "pinned" or "post" when verified (CuratorBinding.reason)
        public long curatorCheckedAt;        // when the last check ended, verified or not (wall clock)
        public boolean curatorCheckFailed;   // that check could not finish (no network, a flood wait): sooner again
        public String curatorPostedBy;       // the channel whose Proxy List post the list was added from (§12.3)
        public final List<String> mirrors = new ArrayList<>();
        /** Proxies the user deleted from this list (round 12): its updates do not bring them back (identities). */
        public final Set<String> deleted = new LinkedHashSet<>();
    }

    public static final class Membership {
        public String proxyId;               // ProxyLink.identity()
        public String listId;
        public String providerName;
        public String providerChannel;
        public String country;
        public int position;
        public int placementRank;            // 0 = none
        public long placementFromSec;
        public long placementUntilSec;
        public String placementSponsor;
    }

    public static final class ProxyMeta {
        public String proxyId;
        public String customName;
        public boolean pinned;
        public boolean removedFromList;      // its list dropped it; kept (pinned: in that list, round 12; in use: My Proxies)
        public int failStreak;               // consecutive failed checks stored (Remove unavailable from 1, R169)
        public long lastOkAt;
        public long lastCheckAt;
        public long lastGoodLatencyMs = -1;
        public String sponsorPeer;           // actual MTProxy promo peer seen for this proxy, if any
    }

    public final List<ListInfo> lists = new ArrayList<>();
    public final List<Membership> memberships = new ArrayList<>();
    public final Map<String, ProxyMeta> proxies = new LinkedHashMap<>();

    public ListInfo list(String id) {
        for (ListInfo l : lists) {
            if (l.id.equals(id)) return l;
        }
        return null;
    }
}
