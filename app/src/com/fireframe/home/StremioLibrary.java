package com.fireframe.home;

import android.content.Context;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/**
 * Client pour l'API cloud de Stremio (api.strem.io).
 *
 * Le serveur local (port 11470) ne fait que du streaming : la bibliotheque vit dans
 * stremio-core et se synchronise vers https://api.strem.io/api/datastoreGet. Cette
 * classe y POSTe avec la cle d'authentification rangee dans les reglages FireFrame
 * (stremio_authkey), puis calcule la progression de chaque media :
 *   - series  : episodes visionnes (bitfield state.watched) / episodes connus (videos) ;
 *   - films   : state.duration et state.timeOffset (ms), sinon la duree Cinemeta.
 *
 * Aucune dependance externe : uniquement le SDK Android, org.json et java.net.
 */
public class StremioLibrary {

    private static final String TAG = "StremioLibrary";

    /** Timeout des connexions reseau (connexion + lecture) en millisecondes. */
    private static final int TIMEOUT_MS = 6000;

    /** API cloud de Stremio. */
    private static final String API = "https://api.strem.io/api/datastoreGet";

    /** Cinemeta, pour la duree des films quand la bibliotheque ne la donne pas. */
    private static final String CINEMETA = "https://v3-cinemeta.strem.io";

    /** Durees de films deja demandees a Cinemeta, en millisecondes (0 = inconnue). */
    private static final HashMap<String, Long> runtimeCache = new HashMap<>();

    /**
     * Listes d'ids de videos de series deja demandees a Cinemeta, triees par
     * saison/episode. La bibliotheque cloud ne contient pas le tableau « videos »
     * (il vit dans le meta de l'addon), donc on le recuperee ici pour aligner
     * le bitfield state.watched. Liste vide = inconnu (mise en cache aussi, pour
     * ne pas re-tenter a chaque rafraichissement).
     */
    private static final HashMap<String, List<String>> seriesVideosCache = new HashMap<>();

    /**
     * Représente un média de la bibliothèque avec sa progression.
     */
    public static class LibItem {
        public String id;
        public String name;
        public String poster;
        /** Progression en pourcentage, bornée entre 0 et 100. */
        public int progressPercent;
        /** true si le média est une série, false si c'est un film. */
        public boolean isSeries;
        /** Derniere modification (ms), pour trier du plus recent au plus ancien. */
        public long mtime;
        /**
         * Identifiant resolvable par Cinemeta (IMDB « tt... ») ; egal a {@link #id} pour les
         * films et pour les séries non resolvables. Sert a interroger Cinemeta (comptage
         * d'episodes) quand l'id de la bibliotheque est un « tmdb:... » que Cinemeta ignore.
         */
        public String cinemetaId;

        public LibItem(String id, String name, String poster, int progressPercent, boolean isSeries) {
            this.id = id;
            this.name = name;
            this.poster = poster;
            this.progressPercent = progressPercent;
            this.isSeries = isSeries;
        }

        @Override
        public String toString() {
            return "LibItem{id='" + id + "', name='" + name + "', progress=" + progressPercent + "%, isSeries=" + isSeries + "}";
        }
    }

    /**
     * Recupere les medias en cours de lecture depuis la bibliotheque cloud de Stremio.
     *
     * Appelle api.strem.io/api/datastoreGet avec la cle du reglage stremio_authkey.
     * Ne conserve que les medias dont la progression est strictement comprise entre
     * 0 et 100, tries de la modification la plus recente (_mtime descendant).
     *
     * @param ctx contexte Android (reglages et logs)
     * @return liste de LibItem en cours, jamais null (liste vide en cas d'echec)
     */
    public static List<LibItem> fetchContinueWatching(Context ctx) {
        List<LibItem> result = new ArrayList<>();
        String authKey = ctx.getSharedPreferences("fireframe", Context.MODE_PRIVATE).getString("stremio_authkey", "");
        if (authKey == null || authKey.trim().isEmpty()) {
            Log.w(TAG, "Pas de cle d'authentification Stremio (reglage stremio_authkey)");
            return result;
        }

        String body = httpPost(API, "{\"authKey\":\"" + authKey.trim() + "\",\"collection\":\"libraryItem\",\"all\":true}");
        if (body == null) {
            Log.e(TAG, "Echec de recuperation de la bibliotheque Stremio (api.strem.io)");
            return result;
        }

        try {
            JSONObject root = new JSONObject(body);
            Object res = root.opt("result");
            JSONArray items = null;
            if (res instanceof JSONArray) {
                items = (JSONArray) res;
            } else if (res instanceof JSONObject) {
                JSONObject ro = (JSONObject) res;
                items = ro.optJSONArray("library");
                if (items == null) items = ro.optJSONArray("Library");
            }
            if (items == null) {
                Log.w(TAG, "Aucune bibliotheque dans la reponse: " + body.substring(0, Math.min(200, body.length())));
                return result;
            }

            for (int i = 0; i < items.length(); i++) {
                JSONObject entry = items.optJSONObject(i);
                if (entry == null) continue;

                // Identification du media : _id (format stremio-core) ou id (ancien format).
                String id = entry.optString("_id", "");
                if (id.isEmpty()) id = entry.optString("id", "");
                String name = entry.optString("name", "");
                String poster = entry.optString("poster", "");
                boolean isSeries = "series".equalsIgnoreCase(entry.optString("type", ""));

                // Comme stremio-core (is_in_continue_watching) : on ignore les medias
                // retires de la bibliotheque, sauf s'ils sont temporaires.
                if (entry.optBoolean("removed", false) && !entry.optBoolean("temp", false)) continue;

                int progress = computeProgress(ctx, entry, isSeries);

                // Filtre : uniquement les medias partiellement visionnes (0 < progress < 100).
                if (progress > 0 && progress < 100) {
                    LibItem it = new LibItem(id, name, poster, progress, isSeries);
                    it.mtime = entry.optLong("_mtime", 0);
                    // Pour les séries, on pre-resout l'id Cinemeta (IMDB via l'ancre du bitfield)
                    // pour que le comptage de nouveaux épisodes fonctionne meme sur un id tmdb:.
                    it.cinemetaId = isSeries ? cinemetaSeriesId(id, entry.optJSONObject("state")) : id;
                    result.add(it);
                }
            }

            // Du plus recent au plus ancien.
            Collections.sort(result, new Comparator<LibItem>() {
                @Override public int compare(LibItem a, LibItem b) { return Long.compare(b.mtime, a.mtime); }
            });
        } catch (Exception e) {
            Log.e(TAG, "Erreur de parsing JSON de la bibliotheque Stremio", e);
            return new ArrayList<>();
        }

        return result;
    }

    /**
     * Calcule le pourcentage de progression d'un media.
     *
     * @param entry    l'entree JSON de la bibliotheque
     * @param isSeries true si le media est une serie
     * @return progression en pourcentage (0-100)
     */
    private static int computeProgress(Context ctx, JSONObject entry, boolean isSeries) {
        JSONObject state = entry.optJSONObject("state");
        if (state == null) state = new JSONObject();
        if (isSeries) {
            String id = entry.optString("_id", "");
            if (id.isEmpty()) id = entry.optString("id", "");
            return seriesProgress(ctx, id, entry, state);
        }
        return movieProgress(ctx, entry, state);
    }

    /**
     * Serie : episodes visionnes / episodes connus.
     *
     * Les videos sont ordonnees par saison puis par episode (comme stremio-core),
     * puis le bitfield state.watched est aligne sur cette liste pour compter les
     * episodes marques comme visionnes.
     *
     * La bibliotheque cloud (stremio-core) ne contient pas le tableau « videos » :
     * il est recuperee chez Cinemeta (meta de la serie) et mis en cache.
     */
    private static int seriesProgress(Context ctx, String id, JSONObject entry, JSONObject state) {
        // state.watched : soit une chaine "{ancre}:{longueur}:{base64}" (format actuel),
        // soit un objet {ancre: "{longueur}:{base64}"} (ancien format, l'ancre est la cle).
        Object watched = state.opt("watched");

        // Une serie sans aucun etat de visionnage (bitfield vide et timesWatched nul)
        // n'est pas « en cours » : on evite la requete Cinemeta — qui repond 404 sur les
        // ids TMDB non resolvables — et on la laisse hors de l'etagere.
        boolean hasWatched = (watched instanceof String && !((String) watched).isEmpty())
                || (watched instanceof JSONObject && ((JSONObject) watched).length() > 0);
        if (!hasWatched && state.optInt("timesWatched", 0) <= 0) return 0;

        // Ancien format : la bibliotheque embarquait deja le tableau « videos ».
        List<String> ids = entryVideoIds(entry);
        if (ids.isEmpty()) ids = seriesVideoIds(ctx, cinemetaSeriesId(id, state));
        if (ids.isEmpty()) return 0;

        int watchedCount = 0;
        if (watched instanceof String) {
            watchedCount = countWatched(null, (String) watched, ids);
        } else if (watched instanceof JSONObject) {
            JSONObject map = (JSONObject) watched;
            Iterator<String> keys = map.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                String val = map.optString(key, "");
                if (!val.isEmpty()) watchedCount = Math.max(watchedCount, countWatched(key, val, ids));
            }
        }
        if (watchedCount <= 0) {
            // Secours : timesWatched compte les episodes visionnes cote stremio-core.
            // S'il est > 0 alors que le bitfield ne compte rien, c'est que le
            // bitfield est illisible ou absent : on l'utilise comme nombre d'episodes.
            int timesWatched = state.optInt("timesWatched", 0);
            if (timesWatched <= 0) return 0;
            watchedCount = Math.min(timesWatched, ids.size());
        }
        return clampPercent((int) Math.round(watchedCount * 100.0 / ids.size()));
    }

    /**
     * Ids de videos embarques dans l'entree de bibliotheque (ancien format),
     * vides si absents. La bibliotheque cloud stremio-core n'en contient pas.
     */
    private static List<String> entryVideoIds(JSONObject entry) {
        List<String> ids = new ArrayList<>();
        JSONArray videos = entry.optJSONArray("videos");
        if (videos == null) return ids;
        for (int i = 0; i < videos.length(); i++) {
            JSONObject v = videos.optJSONObject(i);
            if (v != null) {
                String vid = v.optString("id", "");
                if (!vid.isEmpty()) ids.add(vid);
            }
        }
        Collections.sort(ids, new Comparator<String>() {
            @Override public int compare(String a, String b) {
                int[] pa = videoOrder(a), pb = videoOrder(b);
                if (pa[0] != pb[0]) return Integer.compare(pa[0], pb[0]);
                return Integer.compare(pa[1], pb[1]);
            }
        });
        return ids;
    }

    /**
     * Liste des ids de videos d'une serie, triee par saison puis episode.
     *
     * Source : le tableau « videos » de l'entree (ancien format) sinon le meta
     * Cinemeta de la serie. Seules les entrées dont l'id est un vrai numero
     * d'episode « tt...:S:E » sont conservées (trailers/clips ecartes).
     * Le resultat (vide compris) est mis en cache par id de serie.
     */
    private static List<String> seriesVideoIds(Context ctx, String id) {
        if (id == null || id.isEmpty()) return new ArrayList<>();
        List<String> cached = seriesVideosCache.get(id);
        if (cached != null) return cached;

        List<String> ids = new ArrayList<>();
        String body = httpGet(CINEMETA + "/meta/series/" + id + ".json");
        if (body != null) {
            try {
                JSONArray videos = new JSONObject(body).optJSONObject("meta").optJSONArray("videos");
                if (videos != null) {
                    for (int i = 0; i < videos.length(); i++) {
                        JSONObject v = videos.optJSONObject(i);
                        if (v == null) continue;
                        String vid = v.optString("id", "");
                        if (isEpisodeId(vid)) ids.add(vid);
                    }
                }
            } catch (Exception ignored) { }
        }
        Collections.sort(ids, new Comparator<String>() {
            @Override public int compare(String a, String b) {
                int[] pa = videoOrder(a), pb = videoOrder(b);
                if (pa[0] != pb[0]) return Integer.compare(pa[0], pb[0]);
                return Integer.compare(pa[1], pb[1]);
            }
        });
        seriesVideosCache.put(id, ids);
        return ids;
    }

    /**
     * Determinе l'id a utiliser pour interroger Cinemeta sur une serie. L'id de la
     * bibliotheque s'il est IMDB (« tt... »), sinon l'id IMDB extrait de l'ancre du
     * bitfield state.watched. Beaucoup d'entrees de bibliotheque portent un id TMDB
     * (« tmdb:... ») que Cinemeta ne resout pas (404), alors que l'ancre du bitfield
     * (l'id de la derniere video vue, « tt...:S:E ») est bien un id IMDB : son premier
     * component est l'id IMDB de la serie. Renvoie l'id de la bibliotheque si aucune
     * ancre IMDB n'est trouvable (la requete Cinemeta echouera alors, serie ecartee).
     */
    private static String cinemetaSeriesId(String libraryId, JSONObject state) {
        if (isImdbId(libraryId)) return libraryId;
        String fromAnchor = imdbIdFromAnchor(state == null ? null : state.opt("watched"));
        return fromAnchor != null ? fromAnchor : libraryId;
    }

    /** true si l'id ressemble a un id IMDB : « tt » suivi uniquement de chiffres. */
    private static boolean isImdbId(String id) {
        if (id == null || id.length() <= 2 || !id.startsWith("tt")) return false;
        for (int i = 2; i < id.length(); i++) {
            char c = id.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    /**
     * Extrait l'id IMDB de la serie depuis le bitfield serialise (state.watched).
     * L'ancre est l'id de la derniere video vue ; on retire les deux derniers
     * components (anchorLength puis le base64) par la droite, puis le premier
     * component de l'ancre est l'id IMDB. null si l'ancre n'est pas un id IMDB.
     */
    private static String imdbIdFromAnchor(Object watched) {
        String anchor = null;
        if (watched instanceof String) {
            String[] parts = ((String) watched).split(":");
            if (parts.length > 2) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < parts.length - 2; i++) {
                    if (i > 0) sb.append(':');
                    sb.append(parts[i]);
                }
                anchor = sb.toString();
            }
        } else if (watched instanceof JSONObject) {
            // Ancien format : l'ancre est la cle de l'objet.
            Iterator<String> keys = ((JSONObject) watched).keys();
            if (keys.hasNext()) anchor = keys.next();
        }
        if (anchor == null) return null;
        String first = anchor.split(":")[0];
        return isImdbId(first) ? first : null;
    }

    /**
     * true si l'id ressemble a un vrai numero d'episode « tt1234567:2:5 »
     * (trois components, les deux derniers numeriques).
     */
    private static boolean isEpisodeId(String id) {
        String[] parts = id.split(":");
        if (parts.length != 3) return false;
        try {
            Integer.parseInt(parts[1]);
            Integer.parseInt(parts[2]);
            return true;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    /**
     * Film : position de lecture (state.timeOffset, ms) sur la duree totale.
     *
     * La duree vient de state.duration (ms) quand stremio-core la connait, sinon
     * elle est demandee a Cinemeta (runtime, en minutes). Un film termine compte
     * pour 100 % et sort de l'etagere.
     */
    private static int movieProgress(Context ctx, JSONObject entry, JSONObject state) {
        // Format actuel : flaggedWatched. Ancien format : flags.completed ou completed.
        if (isCompletedTruthy(state.opt("flaggedWatched"))) return 100;
        JSONObject flags = state.optJSONObject("flags");
        if (flags != null && isCompletedTruthy(flags.opt("completed"))) return 100;
        if (isCompletedTruthy(state.opt("completed"))) return 100;

        long position = state.optLong("timeOffset", 0);
        if (position <= 0) return 0;

        long total = state.optLong("duration", 0);
        if (total <= 0) {
            String id = entry.optString("_id", "");
            if (id.isEmpty()) id = entry.optString("id", "");
            total = cinemetaRuntime(ctx, id);
        }
        if (total <= 0 || position >= total) {
            Log.w(TAG, "Film sans duree exploitable (position=" + position + ", duree=" + total + ")");
            return 0;
        }
        return clampPercent((int) Math.round(position * 100.0 / total));
    }

    /**
     * Compte les episodes visionnes dans un bitfield serialise.
     *
     * Format : "{anchorVideoId}:{anchorLength}:{base64(zlib(bytes))}". L'id d'ancre
     * peut contenir des ':' donc les deux derniers components sont retires par la
     * droite. Le bit i correspond a la video d'indice i + offset dans la liste
     * ordonnee, avec offset = anchorLength - indiceAncre - 1 (alignement stremio-core).
     * Les bits sont LSB-first par octet.
     *
     * @param anchorFallback ancre utilisee quand la valeur n'en porte pas (ancien format)
     * @param value          la chaine serialisee
     * @param ids            les ids de videos, dans l'ordre saison/episode
     * @return nombre d'episodes visionnes
     */
    private static int countWatched(String anchorFallback, String value, List<String> ids) {
        try {
            List<String> parts = Arrays.asList(value.split(":"));
            if (parts.size() < 2) return 0;
            String buf64 = parts.get(parts.size() - 1);
            int anchorLength = Integer.parseInt(parts.get(parts.size() - 2));
            String anchor;
            if (parts.size() > 2) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < parts.size() - 2; i++) {
                    if (i > 0) sb.append(':');
                    sb.append(parts.get(i));
                }
                anchor = sb.toString();
            } else {
                anchor = anchorFallback;
            }
            if (anchorLength <= 0) return 0;

            byte[] buf = inflate(Base64.decode(buf64, Base64.DEFAULT));
            if (buf == null || buf.length == 0) return 0;

            int anchorIndex = anchor == null ? -1 : ids.indexOf(anchor);
            int offset = anchorIndex >= 0 ? anchorLength - anchorIndex - 1 : 0;
            if (anchorIndex < 0) Log.w(TAG, "Ancre du bitfield introuvable dans les videos: " + anchor);

            int count = 0;
            int bits = buf.length * 8;
            for (int j = 0; j < ids.size(); j++) {
                int bit = j + offset;
                if (bit < 0 || bit >= bits) continue;
                if ((buf[bit >> 3] & (1 << (bit & 7))) != 0) count++;
            }
            return count;
        } catch (Exception e) {
            Log.w(TAG, "Bitfield illisible: " + e.getMessage());
            return 0;
        }
    }

    /**
     * Extrait (saison, episode) d'un id de video "tt123:S:E". [0, 0] si le format
     * n'est pas reconnu : le tri stable laisse alors les videos dans leur ordre.
     */
    private static int[] videoOrder(String id) {
        String[] parts = id.split(":");
        if (parts.length == 3) {
            try {
                return new int[] { Integer.parseInt(parts[1]), Integer.parseInt(parts[2]) };
            } catch (NumberFormatException ignored) { }
        }
        return new int[] { 0, 0 };
    }

    /**
     * Decompresse un flux zlib ; null en cas d'echec.
     */
    private static byte[] inflate(byte[] data) {
        InflaterInputStream in = null;
        try {
            in = new InflaterInputStream(new ByteArrayInputStream(data), new Inflater());
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int n;
            while ((n = in.read(chunk)) > 0) out.write(chunk, 0, n);
            return out.toByteArray();
        } catch (Exception e) {
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) { }
        }
    }

    /**
     * Duree d'un film selon Cinemeta, en millisecondes ; 0 si inconnue.
     * Le champ runtime est au format "142 min". Resultat mis en cache.
     */
    private static long cinemetaRuntime(Context ctx, String id) {
        if (id == null || id.isEmpty()) return 0;
        Long cached = runtimeCache.get(id);
        if (cached != null) return cached;
        long ms = 0;
        String body = httpGet(CINEMETA + "/meta/movie/" + id + ".json");
        if (body != null) {
            try {
                String runtime = new JSONObject(body).optJSONObject("meta").optString("runtime", "");
                String num = runtime.replaceAll("[^0-9]", "");
                if (!num.isEmpty()) ms = Long.parseLong(num) * 60000L;
            } catch (Exception ignored) { }
        }
        runtimeCache.put(id, ms);
        return ms;
    }

    /**
     * Interprete la valeur d'un drapeau "termine" (completed / flaggedWatched).
     * Accepte les booléens ainsi que les valeurs numeriques (1 = termine).
     */
    private static boolean isCompletedTruthy(Object completed) {
        if (completed instanceof Boolean) {
            return (Boolean) completed;
        }
        if (completed instanceof Number) {
            return ((Number) completed).intValue() != 0;
        }
        if (completed instanceof String) {
            String s = ((String) completed).toLowerCase();
            return "true".equals(s) || "1".equals(s);
        }
        return false;
    }

    /**
     * Borne une progression entre 0 et 100.
     */
    private static int clampPercent(int value) {
        if (value < 0) return 0;
        if (value > 100) return 100;
        return value;
    }

    /**
     * Effectue une requete HTTP POST JSON et retourne le corps de la reponse en UTF-8.
     *
     * @param urlString URL complete
     * @param json      corps JSON de la requete
     * @return le corps de la reponse, ou null en cas d'echec reseau
     */
    private static String httpPost(String urlString, String json) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlString);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(TIMEOUT_MS);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setDoOutput(true);
            OutputStream out = conn.getOutputStream();
            out.write(json.getBytes(Charset.forName("UTF-8")));
            out.flush();
            out.close();

            int status = conn.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) {
                Log.w(TAG, "Reponse HTTP " + status + " pour " + urlString);
                return null;
            }

            InputStream in = conn.getInputStream();
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, Charset.forName("UTF-8")));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line);
            }
            reader.close();
            return sb.toString();
        } catch (Exception e) {
            // Gestion propre des erreurs reseau : on log et on retourne null.
            Log.e(TAG, "Erreur reseau sur " + urlString + " : " + e.getMessage(), e);
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * Effectue une requete HTTP GET et retourne le corps de la reponse en UTF-8.
     *
     * @param urlString URL complete
     * @return le corps de la reponse, ou null en cas d'echec reseau
     */
    private static String httpGet(String urlString) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlString);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(TIMEOUT_MS);
            conn.setRequestProperty("Accept", "application/json");

            int status = conn.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) {
                Log.w(TAG, "Reponse HTTP " + status + " pour " + urlString);
                return null;
            }

            InputStream in = conn.getInputStream();
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, Charset.forName("UTF-8")));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line);
            }
            reader.close();
            return sb.toString();
        } catch (Exception e) {
            Log.e(TAG, "Erreur reseau sur " + urlString + " : " + e.getMessage(), e);
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
