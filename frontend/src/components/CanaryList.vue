<template>
  <v-app-bar height="40" class="mt-5" color="purple-lighten-5" dense dark flat>
    <div style="font-size: 14px; font-weight: bold; color: #333; margin-left: 15px;">
      CANARIES
    </div>
    <v-chip-group v-model="stateFilter" mandatory selected-class="text-deep-purple" class="ml-4">
      <v-chip size="small" value="all" variant="outlined">all {{ counts.all }}</v-chip>
      <v-chip size="small" value="MISSING" variant="outlined" :color="counts.MISSING ? 'red' : undefined">
        missing {{ counts.MISSING }}</v-chip>
      <v-chip size="small" value="HEALTHY" variant="outlined">healthy {{ counts.HEALTHY }}</v-chip>
      <v-chip size="small" value="RETIRED" variant="outlined">retired {{ counts.RETIRED }}</v-chip>
    </v-chip-group>
    <v-spacer></v-spacer>
    <v-text-field v-model="search" density="compact" hide-details variant="solo" flat
        placeholder="filter by team, service or instance" style="max-width: 300px;"
        prepend-inner-icon="mdi-magnify"></v-text-field>
    <v-btn size="small" variant="text" color="#333" @click="fetchData()" title="Reload">
      <v-icon>mdi-database-refresh</v-icon>
    </v-btn>
  </v-app-bar>

  <v-container fluid class="pt-2">

    <v-alert density="compact" variant="tonal" color="purple" class="mb-3" style="font-size: 12px;">
      Each canary is an alert that fires all the time, proving that its service's logs or
      metrics can still reach alertmanager. When one stops arriving (or reports unhealthy)
      for longer than <strong>{{ settings.graceSeconds }}s</strong>, alertviewer sends
      <strong>CanaryMissing</strong> to that canary's alertmanager with the canary's team and severity.
      Canaries register themselves the first time they are seen. Retire a canary whose service was removed on purpose.
    </v-alert>

    <div v-if="loading && !loaded" style="font-size: 12px; color: #777;">Loading…</div>

    <v-card v-for="am in alertmanagers" :key="am.name" class="mb-4" variant="outlined">
      <v-card-item class="bg-purple-lighten-4 py-2">
        <v-card-title style="font-size: 14px;">
          <v-icon size="18" class="mb-1">mdi-server</v-icon> {{ am.name }}
          <span style="font-size: 12px; font-weight: normal; color: #555;" class="ml-2">
            {{ amRows(am.name).length }} shown of {{ amAll(am.name).length }}
          </span>
          <v-chip v-if="!am.judging" size="x-small" label color="orange" class="ml-2"
              title="This alertmanager is not being polled successfully, so its canaries are not being judged">
            not judging: not polled</v-chip>
          <v-chip v-else-if="warmingUp(am)" size="x-small" label color="blue" class="ml-2"
              title="Polling started recently; canaries get one grace period before being judged">
            warming up</v-chip>
          <v-chip v-for="s in am.degraded" :key="s" size="x-small" label color="red" class="ml-2"
              :title="'Most ' + s + ' canaries here are missing: CanaryPipelineDegraded is firing'">
            <v-icon start size="14">mdi-pipe-disconnected</v-icon>{{ s }} pipeline degraded</v-chip>
        </v-card-title>
      </v-card-item>

      <div v-if="amAll(am.name).length == 0" class="pa-3" style="font-size: 12px; color: #777;">
        No canaries have reported to this alertmanager yet.
      </div>
      <div v-else-if="amRows(am.name).length == 0" class="pa-3" style="font-size: 12px; color: #777;">
        Nothing matches the filter.
      </div>

      <v-table v-else density="compact" class="canary-table">
        <thead>
          <tr>
            <th>state</th>
            <th>team</th>
            <th>service</th>
            <th>instance</th>
            <th>source</th>
            <th>severity</th>
            <th>last healthy</th>
            <th>detail</th>
            <th v-if="isAdmin"></th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="c in amRows(am.name)" :key="c.id" :class="{ 'canary-missing': c.state == 'MISSING', 'canary-retired': c.state == 'RETIRED' }">
            <td>
              <v-chip size="x-small" label :color="stateColor(c.state)" variant="flat">{{ c.state.toLowerCase() }}</v-chip>
            </td>
            <td>{{ c.team }}</td>
            <td><strong>{{ c.service }}</strong></td>
            <td><span v-if="c.instance">{{ c.instance }}</span><span v-else style="color: #94a3b8;">whole service</span></td>
            <td>
              <v-icon size="16" class="mr-1" :title="c.source">{{ sourceIcon(c.source) }}</v-icon>{{ c.source }}
              <span style="color: #94a3b8;"> · {{ c.mode }}</span>
            </td>
            <td>
              <v-chip size="x-small" label variant="tonal" :color="c.severity == 'critical' ? 'red' : 'grey'"
                  :title="c.severity == 'critical' ? 'CanaryMissing for this canary is a call-in' : ''">
                {{ c.severity }}</v-chip>
            </td>
            <td :title="fmt(c.lastHealthy)">{{ ago(c.lastHealthy) }}</td>
            <td style="font-size: 11px; color: #555;">
              <template v-if="c.state == 'MISSING'">
                {{ c.reason }} since {{ fmt(c.missingSince) }}
                <span v-if="c.lastNotified"> · alert sent {{ ago(c.lastNotified) }}</span>
                <span v-else style="color: #b45309;"> · alert not sent yet</span>
              </template>
              <template v-else-if="c.state == 'RETIRED'">
                retired by {{ c.retiredBy }} {{ ago(c.retiredAt) }}
              </template>
              <template v-else>
                seen {{ ago(c.lastSeen) }} · registered {{ fmt(c.firstSeen) }}
              </template>
            </td>
            <td v-if="isAdmin" style="white-space: nowrap;">
              <v-btn v-if="c.state != 'RETIRED'" size="x-small" variant="text" color="#555"
                  title="Stop expecting this canary (it comes back by itself if it reports again)"
                  @click="act('put', 'canary/retire', c, 'retire')">
                <v-icon>mdi-archive-arrow-down-outline</v-icon></v-btn>
              <v-btn v-else size="x-small" variant="text" color="#555" title="Expect this canary again"
                  @click="act('put', 'canary/restore', c, 'restore')">
                <v-icon>mdi-archive-arrow-up-outline</v-icon></v-btn>
              <v-btn size="x-small" variant="text" color="red" title="Forget this canary entirely"
                  @click="act('delete', 'canary', c, 'delete')">
                <v-icon>mdi-delete-outline</v-icon></v-btn>
            </td>
          </tr>
        </tbody>
      </v-table>
    </v-card>

    <div v-if="loaded" style="font-size: 11px; color: #94a3b8;">
      Re-sent every {{ settings.resendSeconds }}s while missing.
      Pipeline degraded when at least {{ Math.round(settings.degradedFraction * 100) }}% of
      {{ settings.degradedMin }}+ canaries from one source are missing.
      <span v-if="settings.autoRetireDays > 0">Canaries missing for {{ settings.autoRetireDays }} days are retired automatically.</span>
      Last evaluated {{ ago(settings.lastEvaluation) }}.
    </div>
  </v-container>
</template>

<script>
  import axios from 'axios';

  const STATE_ORDER = { MISSING: 0, HEALTHY: 1, RETIRED: 2 };

  export default {
    name: 'CanaryList',
    props: {
      cortana_token: String,
      cortana_user: String,
      cortana_role: String,
    },
    emits: ['alert'],
    data() {
      return {
        canaries: [],
        alertmanagers: [],
        settings: {},
        serverNow: Date.now(),
        loading: false,
        loaded: false,
        search: '',
        stateFilter: 'all',
        timer: null,
      }
    },
    computed: {
      isAdmin() {
        return this.cortana_role == 'admin';
      },
      counts() {
        const n = { all: this.canaries.length, MISSING: 0, HEALTHY: 0, RETIRED: 0 };
        this.canaries.forEach(c => { n[c.state] = (n[c.state] || 0) + 1; });
        return n;
      },
      filtered() {
        const term = (this.search || '').trim().toLowerCase();
        return this.canaries
          .filter(c => this.stateFilter == 'all' || c.state == this.stateFilter)
          .filter(c => term == '' || [c.team, c.service, c.instance, c.source, c.mode]
              .some(v => (v || '').toLowerCase().includes(term)))
          .sort((a, b) => (STATE_ORDER[a.state] - STATE_ORDER[b.state])
              || (a.team || '').localeCompare(b.team || '')
              || (a.service || '').localeCompare(b.service || '')
              || (a.instance || '').localeCompare(b.instance || ''));
      },
    },
    watch: {
      // Only ResultList logs in, so the token can arrive after this screen mounts.
      cortana_token: {
        immediate: true,
        handler(token) {
          if (token) { this.fetchData(); }
        }
      }
    },
    mounted() {
      // canary state moves once per ingest cycle (30s), so match it
      this.timer = setInterval(() => this.fetchData(), 30000);
    },
    unmounted() {
      clearInterval(this.timer);
    },
    methods: {
      fetchData() {
        if (!this.cortana_token) { return; }
        this.loading = true;
        axios
          .get(this.baseUrl + "canaries", {headers: {"CORTANA-TOKEN": this.cortana_token}})
          .then(response => {
            const p = response.data.payload;
            this.canaries = p.canaries || [];
            this.alertmanagers = p.alertmanagers || [];
            this.settings = p.settings || {};
            this.serverNow = p.now || Date.now();
            this.loading = false;
            this.loaded = true;
          })
          .catch(error => {
            this.$emit("alert", error, "error");
            this.loading = false;
          });
      },
      act(method, path, c, verb) {
        const what = c.service + (c.instance ? '/' + c.instance : '') + ' on ' + c.alertmanager;
        if (verb == 'delete' && !window.confirm('Forget canary ' + what + '? It registers again if it reports.')) { return; }
        axios({ method, url: this.baseUrl + path + "?id=" + encodeURIComponent(c.id),
                headers: {"CORTANA-TOKEN": this.cortana_token} })
          .then(response => {
            this.$emit("alert", response.data.message, "success");
            this.fetchData();
          })
          .catch(error => this.$emit("alert", error, "error"));
      },
      amAll(name) {
        return this.canaries.filter(c => c.alertmanager == name);
      },
      amRows(name) {
        return this.filtered.filter(c => c.alertmanager == name);
      },
      warmingUp(am) {
        return am.pollingSince && (this.serverNow - am.pollingSince) < (this.settings.graceSeconds || 0) * 1000;
      },
      stateColor(state) {
        return state == 'MISSING' ? 'red' : state == 'HEALTHY' ? '#339933' : 'grey';
      },
      sourceIcon(source) {
        return source == 'loki' ? 'mdi-text-box-outline' : source == 'prometheus' ? 'mdi-chart-line' : 'mdi-help-circle-outline';
      },
      ago(ms) {
        if (!ms) { return 'never'; }
        const s = Math.max(0, Math.round((this.serverNow - ms) / 1000));
        if (s < 90) { return s + 's ago'; }
        if (s < 5400) { return Math.round(s / 60) + 'm ago'; }
        if (s < 172800) { return Math.round(s / 3600) + 'h ago'; }
        return Math.round(s / 86400) + 'd ago';
      },
      fmt(ms) {
        if (!ms) { return 'never'; }
        // everything in this tool is UTC
        return new Date(ms).toISOString().replace('T', ' ').substring(0, 19) + 'Z';
      },
    }
  }
</script>

<style scoped>
.canary-table {
  font-size: 12px;
}
.canary-table th {
  font-size: 11px !important;
  color: #64748b !important;
}
.canary-missing {
  background: #fef2f2;
}
.canary-retired {
  opacity: 0.55;
}
</style>
