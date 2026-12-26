package com.fireframe.home;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;

/**
 * Client pour l'API locale de Stremio.
 *
 * Récupère la liste des médias en cours ("Continue Watching") ainsi que les
 * métadonnées de progression (films via flags.completed, séries via la dernière
 * vidéo visitée).
 *
 * Aucune dépendance externe : uniquement le SDK Android, org.json et java.net.
 */
public class StremioLibrary {

    private static final String TAG = "StremioLibrary";

    /** Timeout des connexions réseau (connexion + lecture) en millisecondes. */
    private static final int TIMEOUT_MS = 3000;

    /** Hôte local de l'API Stremio. */
    private static final String HOST = "http://127.0.0.1:";

    /** Chemin principal (découverte / bibliothèque). */
    private static final String PATH_DISCOVER = "/library/services/discover";

    /** Chemin de repli si discover échoue. */
    private static final String PATH_LIBRARY = "/library";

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
     * Récupère les médias en cours de lecture depuis l'API locale de Stremio.
     *
     * Tente d'abord /library/services/discover, puis se replie sur /library en cas d'échec.
     * Ne conserve que les médias dont la progression est strictement comprise entre 0 et 100.
     *
     * @param ctx  contexte Android (utilisé pour les logs)
     * @param port port de l'API Stremio (11470 par défaut)
     * @return liste de LibItem en cours, jamais null (liste vide en cas d'échec)
     */
    public static List<LibItem> fetchContinueWatching(Context ctx, int port) {
        List<LibItem> result = new ArrayList<>();

        // On essaie le endpoint principal, puis le endpoint de repli.
        String body = httpGet(HOST + port + PATH_DISCOVER);
        if (body == null) {
            Log.w(TAG, "Endpoint discover indisponible, repli sur /library");
            body = httpGet(HOST + port + PATH_LIBRARY);
        }
        if (body == null) {
            Log.e(TAG, "Echec de recuperation de la bibliotheque Stremio (port " + port + ")");
            return result;
        }

        try {
            JSONObject root = new JSONObject(body);

            // Le tableau peut se trouver sous "Library" ou sous "discover".
            JSONArray items = null;
            if (root.has("Library")) {
                items = root.getJSONArray("Library");
            } else if (root.has("discover")) {
                items = root.getJSONArray("discover");
            }

            if (items == null) {
                Log.w(TAG, "Aucun tableau Library/discover trouve dans la reponse");
                return result;
            }

            for (int i = 0; i < items.length(); i++) {
                JSONObject entry = items.optJSONObject(i);
                if (entry == null) {
                    continue;
                }

                // Identification du média : id ou stremio_id.
                String id = entry.optString("id", null);
                if (id == null || id.isEmpty()) {
                    id = entry.optString("stremio_id", null);
                }
                String name = entry.optString("name", "");
                String poster = entry.optString("poster", "");

                // Determination du type : serie ou film.
                String type = entry.optString("type", "");
                boolean isSeries = "series".equalsIgnoreCase(type);

                int progress = computeProgress(entry, isSeries);

                // Filtre : uniquement les medias partiellement visionnes (0 < progress < 100).
                if (progress > 0 && progress < 100) {
                    result.add(new LibItem(id, name, poster, progress, isSeries));
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "Erreur de parsing JSON de la bibliotheque Stremio", e);
            return new ArrayList<>();
        }

        return result;
    }

    /**
     * Calcule le pourcentage de progression d'un média.
     *
     * Film   : base sur flags.completed (100 si termine, 0 sinon).
     * Serie  : base sur la derniere video visitée :
     *          timeVisited / (timeVisited + remaining) * 100, avec protection division par zero.
     *
     * @param entry    l'entrée JSON de la bibliothèque
     * @param isSeries true si le média est une série
     * @return progression en pourcentage (0-100)
     */
    private static int computeProgress(JSONObject entry, boolean isSeries) {
        if (isSeries) {
            JSONArray videos = entry.optJSONArray("videos");
            if (videos != null && videos.length() > 0) {
                JSONObject video = videos.optJSONObject(0);
                if (video != null) {
                    long timeVisited = video.optLong("timeVisited", 0);
                    long remaining = video.optLong("remaining", 0);
                    long total = timeVisited + remaining;
                    // Protection division par zero : si total == 0, progression nulle.
                    if (total > 0) {
                        double percent = (double) timeVisited / (double) total * 100.0;
                        return clampPercent((int) Math.round(percent));
                    }
                }
            }
            return 0;
        } else {
            // Film : on se base sur le drapeau "completed".
            JSONObject flags = entry.optJSONObject("flags");
            if (flags != null) {
                Object completed = flags.opt("completed");
                if (isCompletedTruthy(completed)) {
                    return 100;
                }
            }
            return 0;
        }
    }

    /**
     * Interprete la valeur de flags.completed.
     * Accepte les booléens ainsi que les valeurs numériques (1 = termine).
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
     * Effectue une requête HTTP GET et retourne le corps de la réponse en UTF-8.
     *
     * @param urlString URL complète (http://127.0.0.1:port/chemin)
     * @return le corps de la réponse, ou null en cas d'échec réseau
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
            // Gestion propre des erreurs réseau : on log et on retourne null.
            Log.e(TAG, "Erreur réseau sur " + urlString + " : " + e.getMessage(), e);
            return null;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }
}
