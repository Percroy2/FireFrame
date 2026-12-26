package com.fireframe.home;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

/**
 * Découverte de contenu via l'API publique de Cinemeta (Stremio).
 *
 * - Récupère le contenu le plus populaire (catalogues « top » films et séries de Cinemeta).
 * - Compte les épisodes disponibles d'une série pour détecter
 *   les nouveaux épisodes par rapport à un compteur connu.
 *
 * Utilise uniquement HttpURLConnection et org.json (compatibles Android 7.1.2 / d8).
 * Toutes les requêtes ont un timeout de 3000 ms et retournent une valeur
 * neutre (liste vide / 0) en cas d'erreur.
 */
public final class StremioDiscovery {

    /**
     * Base de l'API Cinemeta. L'hote « v3 » est obligatoire : l'hote sans « v3 »
     * (cinemeta.strem.io) repond 200 avec un corps vide, ce qui rend tout JSON illisible.
     */
    private static final String BASE_URL = "https://v3-cinemeta.strem.io";

    /** URL du manifeste : sert à vérifier que le service est joignable. */
    private static final String MANIFEST_URL = BASE_URL + "/manifest.json";

    /**
     * Catalogues « top » (contenu le plus populaire) de Cinemeta. Cinemeta n'expose pas
     * de catalogue « trending » (il repond 500 dessus) ; on fusionne les films et les
     * séries les plus populaires pour former le carrousel de découverte.
     */
    private static final String CATALOG_MOVIE_URL = BASE_URL + "/catalog/movie/top.json";
    private static final String CATALOG_SERIES_URL = BASE_URL + "/catalog/series/top.json";

    /** Timeout de connexion et de lecture : 3 secondes. */
    private static final int TIMEOUT_MS = 3000;

    /** Nombre maximum de tendances renvoyées par fetchTrending(). */
    private static final int MAX_TRENDING = 10;

    /** Classe utilitaire : pas d'instance. */
    private StremioDiscovery() {
    }

    /**
     * Élément de tendance (film ou série) issu du catalogue Cinemeta.
     */
    public static class TrendItem {
        /** Identifiant Cinemeta (ex. "tt1234567"). */
        public final String id;
        /** Titre du contenu. */
        public final String name;
        /** URL de l'affiche (poster), vide si absente. */
        public final String poster;
        /** Type de contenu : "movie" ou "series". */
        public final String type;

        public TrendItem(String id, String name, String poster, String type) {
            this.id = id;
            this.name = name;
            this.poster = poster;
            this.type = type;
        }
    }

    /**
     * Récupère les 10 premières tendances (films et séries les plus populaires) de Cinemeta.
     *
     * Étapes :
     * 1. Vérifie la disponibilité de Cinemeta via le manifeste.
     * 2. Télécharge les catalogues « top » films et séries.
     * 3. Extrait id / name / poster / type de chaque « metas » et entrelace les deux listes.
     *
     * @param ctx contexte Android (non utilisé directement, conservé pour la signature).
     * @return liste de maximum 10 TrendItem, ou liste vide en cas d'erreur.
     */
    public static List<TrendItem> fetchTrending(Context ctx) {
        try {
            // 1) Vérification de la disponibilité du service via le manifeste.
            String manifest = httpGet(MANIFEST_URL);
            if (manifest == null) {
                return new ArrayList<>(); // Cinemeta injoignable.
            }

            // 2) Téléchargement des catalogues « top » films et séries.
            List<TrendItem> movies = parseCatalog(httpGet(CATALOG_MOVIE_URL));
            List<TrendItem> series = parseCatalog(httpGet(CATALOG_SERIES_URL));

            // 3) Entrelace films et séries pour un carrousel varié, borné à MAX_TRENDING.
            List<TrendItem> result = new ArrayList<>();
            int mi = 0, si = 0;
            while (result.size() < MAX_TRENDING && (mi < movies.size() || si < series.size())) {
                if (mi < movies.size()) result.add(movies.get(mi++));
                if (result.size() >= MAX_TRENDING) break;
                if (si < series.size()) result.add(series.get(si++));
            }
            return result;
        } catch (Exception e) {
            // Réseau, JSON invalide, etc. : on retourne une liste vide.
            return new ArrayList<>();
        }
    }

    /**
     * Extrait id / name / poster / type du tableau « metas » d'un catalogue Cinemeta.
     * Renvoie une liste vide si le corps est absent ou illisible.
     */
    private static List<TrendItem> parseCatalog(String json) {
        List<TrendItem> result = new ArrayList<>();
        if (json == null) return result;
        try {
            JSONObject root = new JSONObject(json);
            JSONArray metas = root.optJSONArray("metas");
            if (metas == null) return result;
            for (int i = 0; i < metas.length(); i++) {
                JSONObject meta = metas.optJSONObject(i);
                if (meta == null) continue;

                // L'identifiant peut être sous "_id" ou "id".
                String id = meta.optString("_id", "");
                if (id.length() == 0) id = meta.optString("id", "");
                if (id.length() == 0) continue; // Entrée sans identifiant : ignorée.

                result.add(new TrendItem(id, meta.optString("name", ""), meta.optString("poster", ""), meta.optString("type", "")));
            }
        } catch (Exception e) {
            // JSON invalide : on retourne la liste (vide) accumulée.
        }
        return result;
    }

    /**
     * Compte les épisodes disponibles d'une série via Cinemeta.
     *
     * Requête : GET https://cinemeta.strem.io/meta/series/{seriesId}.json
     * puis lecture du tableau « videos » de l'objet « meta ».
     *
     * Seules les entrées ressemblant à de vrais épisodes sont comptées
     * (celles qui portent une saison, un numéro d'épisode ou un numéro) ;
     * les trailers/clipps sont ainsi écartés. Si aucune entrée ne correspond,
     * on retombe sur la taille brute du tableau « videos ».
     *
     * @param ctx                contexte Android (non utilisé directement).
     * @param seriesId           identifiant de la série (ex. "tt1234567").
     * @param knownEpisodesCount nombre d'épisodes déjà connus (pour comparaison).
     * @return nombre d'épisodes disponibles, ou 0 en cas d'erreur.
     */
    public static int countNewEpisodes(Context ctx, String seriesId, int knownEpisodesCount) {
        try {
            String url = BASE_URL + "/meta/series/" + seriesId + ".json";
            String json = httpGet(url);
            if (json == null) {
                return 0; // Série injoignable.
            }

            JSONObject root = new JSONObject(json);
            JSONObject meta = root.optJSONObject("meta");
            if (meta == null) {
                return 0;
            }

            JSONArray videos = meta.optJSONArray("videos");
            if (videos == null) {
                return 0;
            }

            // Comptage des vrais épisodes (saison / episode / number présents).
            int episodes = 0;
            for (int i = 0; i < videos.length(); i++) {
                JSONObject video = videos.optJSONObject(i);
                if (video == null) {
                    continue;
                }
                if (video.has("season") || video.has("episode") || video.has("number")) {
                    episodes++;
                }
            }

            // Si aucune entrée n'a de saison/épisode, on utilise la taille brute.
            return episodes > 0 ? episodes : videos.length();
        } catch (Exception e) {
            // Réseau, JSON invalide, etc. : on retourne 0.
            return 0;
        }
    }

    /**
     * Effectue une requête GET et retourne le corps de la réponse en UTF-8.
     *
     * @return le contenu texte, ou null si la requête échoue (timeout, HTTP != 200, IOException...).
     */
    private static String httpGet(String urlStr) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(TIMEOUT_MS);
            conn.setInstanceFollowRedirects(true);
            conn.connect();

            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                return null; // Réponse HTTP inattendue.
            }

            InputStream in = conn.getInputStream();
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(in, "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line);
            }
            reader.close();
            return sb.toString();
        } catch (Exception e) {
            // Timeout, IOException, etc. : on signale l'échec par null.
            return null;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }
}
