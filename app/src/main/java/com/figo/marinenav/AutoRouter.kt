package com.figo.marinenav

import android.database.sqlite.SQLiteDatabase
import android.graphics.BitmapFactory
import android.graphics.Color
import org.osmdroid.util.GeoPoint
import java.io.File
import java.util.PriorityQueue
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sinh
import kotlin.math.tan

/**
 * Calcule un itinéraire entre deux points en évitant la terre et en préférant les eaux profondes,
 * en analysant les couleurs des tuiles d'une carte MBTiles raster bathymétrique et en cherchant un
 * chemin par A* pondéré (coût selon la profondeur) sur une grille de blocs de pixels.
 *
 * Style de carte attendu (premier jet, à ajuster si besoin) :
 *  - blanc = mer navigable normalement (coût le plus faible)
 *  - bleu clair = zone peu profonde (praticable, mais évitée si possible)
 *  - bleu foncé = zone très peu profonde (praticable en tout dernier recours seulement)
 *  - jaune = terre (jamais praticable)
 */
object AutoRouter {

    class NoWaterPathException(message: String) : Exception(message)

    // Taille de chaque case de la grille, en pixels de tuile source (256x256 par tuile) :
    // plus petit = plus précis mais plus lent à calculer.
    private const val BLOCK_PX = 16
    private const val BLOCKS_PER_TILE = 256 / BLOCK_PX

    // Nombre max de tuiles analysées : au-delà, on redescend d'un niveau de zoom (carte moins
    // détaillée mais zone couverte plus grande), pour rester praticable sur un téléphone.
    private const val MAX_TILES = 64
    private const val MAX_WAYPOINTS = 60

    // Coûts relatifs de déplacement selon la profondeur (1.0 = coût normal en mer).
    private const val COST_DEEP = 1.0
    private const val COST_SHALLOW = 8.0
    private const val COST_VERY_SHALLOW = 30.0
    private const val COST_UNKNOWN = 3.0 // couleur non reconnue (texte, symbole...) : prudence modérée
    private const val COST_LAND = Double.POSITIVE_INFINITY

    /** Conserve la compatibilité avec l'appel à une seule carte. */
    fun computeRoute(
        mbtilesFile: File,
        minZoom: Int,
        maxZoom: Int,
        start: GeoPoint,
        end: GeoPoint
    ): List<GeoPoint> = computeRoute(listOf(mbtilesFile), minZoom, maxZoom, start, end)

    /**
     * Comme [computeRoute] mais peut combiner plusieurs cartes MBTiles chargées en même temps :
     * pour chaque tuile, on prend la première carte de la liste qui a une donnée à cet endroit
     * (les cartes suivantes ne comblent que les trous des précédentes), exactement comme
     * l'affichage de la carte dans MainActivity.
     */
    fun computeRoute(
        mbtilesFiles: List<File>,
        minZoom: Int,
        maxZoom: Int,
        start: GeoPoint,
        end: GeoPoint
    ): List<GeoPoint> {
        if (mbtilesFiles.isEmpty()) throw NoWaterPathException("Aucune carte chargée")
        var zoom = maxZoom.coerceAtLeast(minZoom)
        var bounds = tileBounds(start, end, zoom)
        while (zoom > minZoom && tileCount(bounds) > MAX_TILES) {
            zoom -= 1
            bounds = tileBounds(start, end, zoom)
        }
        val (minTileX, minTileY, maxTileX, maxTileY) = bounds

        val cols = (maxTileX - minTileX + 1) * BLOCKS_PER_TILE
        val rows = (maxTileY - minTileY + 1) * BLOCKS_PER_TILE
        val cost = Array(rows) { DoubleArray(cols) }

        val dbs = mbtilesFiles.mapNotNull {
            try {
                SQLiteDatabase.openDatabase(it.path, null, SQLiteDatabase.OPEN_READONLY)
            } catch (e: Exception) {
                null // une carte illisible ne doit pas empêcher le calcul avec les autres
            }
        }
        try {
            for (tx in minTileX..maxTileX) {
                for (ty in minTileY..maxTileY) {
                    loadTileIntoGrid(dbs, zoom, tx, ty, minTileX, minTileY, cost)
                }
            }
        } finally {
            dbs.forEach { it.close() }
        }

        val startCell = geoToCell(start, minTileX, minTileY, zoom, cols, rows)
        val endCell = geoToCell(end, minTileX, minTileY, zoom, cols, rows)
        // Le départ et l'arrivée doivent rester praticables même si la case tombe pile sur un
        // pixel classé "terre" (ex : précision limitée près d'un quai ou d'une côte).
        if (!cost[startCell.second][startCell.first].isFinite()) cost[startCell.second][startCell.first] = COST_DEEP
        if (!cost[endCell.second][endCell.first].isFinite()) cost[endCell.second][endCell.first] = COST_DEEP

        val path = aStar(cost, startCell, endCell)
            ?: throw NoWaterPathException("Aucun passage possible entre ces deux points (terre sur tout le pourtour)")

        val straightened = straightenPath(path, cost)
        return capWaypoints(straightened, MAX_WAYPOINTS).map { (col, row) ->
            cellToGeo(col, row, minTileX, minTileY, zoom)
        }
    }

    private fun loadTileIntoGrid(
        dbs: List<SQLiteDatabase>,
        zoom: Int,
        tx: Int,
        ty: Int,
        minTileX: Int,
        minTileY: Int,
        cost: Array<DoubleArray>
    ) {
        val tmsY = (1 shl zoom) - 1 - ty
        // Première carte de la liste qui a une tuile à cet endroit ; les suivantes ne comblent
        // que les trous de coverage des précédentes (même logique que l'affichage sur la carte).
        var blob: ByteArray? = null
        for (db in dbs) {
            blob = db.rawQuery(
                "SELECT tile_data FROM tiles WHERE zoom_level=? AND tile_column=? AND tile_row=?",
                arrayOf(zoom.toString(), tx.toString(), tmsY.toString())
            ).use { c -> if (c.moveToFirst()) c.getBlob(0) else null }
            if (blob != null) break
        }

        val baseRow = (ty - minTileY) * BLOCKS_PER_TILE
        val baseCol = (tx - minTileX) * BLOCKS_PER_TILE

        if (blob == null) {
            // Pas de tuile à cet endroit : on suppose de la mer navigable plutôt que de bloquer
            // tout le trajet (souvent une zone hors couverture de la carte).
            for (r in 0 until BLOCKS_PER_TILE) for (c in 0 until BLOCKS_PER_TILE) {
                cost[baseRow + r][baseCol + c] = COST_DEEP
            }
            return
        }
        val bmp = BitmapFactory.decodeByteArray(blob, 0, blob.size)
        if (bmp == null) {
            for (r in 0 until BLOCKS_PER_TILE) for (c in 0 until BLOCKS_PER_TILE) {
                cost[baseRow + r][baseCol + c] = COST_DEEP
            }
            return
        }
        val blockPxScaled = ((BLOCK_PX * bmp.width.toDouble() / 256.0).toInt()).coerceAtLeast(1)
        for (r in 0 until BLOCKS_PER_TILE) {
            for (c in 0 until BLOCKS_PER_TILE) {
                val px = (c * blockPxScaled).coerceAtMost(bmp.width - 1)
                val py = (r * blockPxScaled).coerceAtMost(bmp.height - 1)
                cost[baseRow + r][baseCol + c] = classifyCost(bmp.getPixel(px, py))
            }
        }
        bmp.recycle()
    }

    /**
     * Classe une couleur de pixel selon le style de carte bathymétrique attendu :
     * blanc (mer), bleu clair (peu profond), bleu foncé (très peu profond), jaune (terre).
     */
    private fun classifyCost(pixel: Int): Double {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)

        // Blanc / quasi-blanc : les 3 canaux hauts et proches les uns des autres.
        val spread = max(r, max(g, b)) - min(r, min(g, b))
        if (r > 195 && g > 195 && b > 195 && spread < 30) {
            return COST_DEEP
        }
        // Jaune (terre) : rouge et vert hauts, bleu nettement en retrait.
        if (r > 150 && g > 130 && (r - b) > 55 && (g - b) > 35) {
            return COST_LAND
        }
        // Bleu (clair ou foncé) : bleu dominant sur les deux autres canaux.
        if (b > r + 10 && b > g) {
            val brightness = (r + g + b) / 3
            return if (brightness > 150) COST_SHALLOW else COST_VERY_SHALLOW
        }
        return COST_UNKNOWN
    }

    // --- Grille <-> tuiles (projection Web Mercator standard) ---

    private fun lonToTileX(lon: Double, zoom: Int): Double = (lon + 180.0) / 360.0 * (1 shl zoom)

    private fun latToTileY(lat: Double, zoom: Int): Double {
        val latRad = Math.toRadians(lat)
        return (1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / PI) / 2.0 * (1 shl zoom)
    }

    private fun tileXToLon(x: Double, zoom: Int): Double = x / (1 shl zoom) * 360.0 - 180.0

    private fun tileYToLat(y: Double, zoom: Int): Double {
        val n = PI - 2.0 * PI * y / (1 shl zoom)
        return Math.toDegrees(atan(sinh(n)))
    }

    private fun tileBounds(start: GeoPoint, end: GeoPoint, zoom: Int): IntArray {
        val x1 = lonToTileX(start.longitude, zoom)
        val y1 = latToTileY(start.latitude, zoom)
        val x2 = lonToTileX(end.longitude, zoom)
        val y2 = latToTileY(end.latitude, zoom)
        val minX = min(x1, x2)
        val maxX = max(x1, x2)
        val minY = min(y1, y2)
        val maxY = max(y1, y2)
        val padX = (maxX - minX).coerceAtLeast(1.0) * 0.3
        val padY = (maxY - minY).coerceAtLeast(1.0) * 0.3
        val maxTile = (1 shl zoom) - 1
        val tMinX = floor(minX - padX).toInt().coerceIn(0, maxTile)
        val tMaxX = ceil(maxX + padX).toInt().coerceIn(0, maxTile)
        val tMinY = floor(minY - padY).toInt().coerceIn(0, maxTile)
        val tMaxY = ceil(maxY + padY).toInt().coerceIn(0, maxTile)
        return intArrayOf(tMinX, tMinY, tMaxX, tMaxY)
    }

    private fun tileCount(b: IntArray) = (b[2] - b[0] + 1) * (b[3] - b[1] + 1)

    private fun geoToCell(
        point: GeoPoint, minTileX: Int, minTileY: Int, zoom: Int, cols: Int, rows: Int
    ): Pair<Int, Int> {
        val tx = lonToTileX(point.longitude, zoom)
        val ty = latToTileY(point.latitude, zoom)
        val col = (((tx - minTileX) * BLOCKS_PER_TILE).toInt()).coerceIn(0, cols - 1)
        val row = (((ty - minTileY) * BLOCKS_PER_TILE).toInt()).coerceIn(0, rows - 1)
        return Pair(col, row)
    }

    private fun cellToGeo(col: Int, row: Int, minTileX: Int, minTileY: Int, zoom: Int): GeoPoint {
        val tx = minTileX + (col + 0.5) / BLOCKS_PER_TILE
        val ty = minTileY + (row + 0.5) / BLOCKS_PER_TILE
        return GeoPoint(tileYToLat(ty, zoom), tileXToLon(tx, zoom))
    }

    // --- Recherche de chemin A* pondéré par le coût de chaque case ---

    private fun aStar(cost: Array<DoubleArray>, start: Pair<Int, Int>, end: Pair<Int, Int>): List<Pair<Int, Int>>? {
        val rows = cost.size
        val cols = cost[0].size
        fun inBounds(x: Int, y: Int) = x in 0 until cols && y in 0 until rows
        fun passable(x: Int, y: Int) = inBounds(x, y) && cost[y][x].isFinite()

        val (sx, sy) = start
        val (ex, ey) = end
        if (!passable(sx, sy) || !passable(ex, ey)) return null

        fun key(x: Int, y: Int) = x.toLong() * 100000L + y
        fun heuristic(x: Int, y: Int) = hypot((x - ex).toDouble(), (y - ey).toDouble())

        data class Node(val x: Int, val y: Int, val f: Double)

        val open = PriorityQueue<Node>(compareBy { it.f })
        val cameFrom = HashMap<Long, Long>()
        val gScore = HashMap<Long, Double>()
        gScore[key(sx, sy)] = 0.0
        open.add(Node(sx, sy, heuristic(sx, sy)))

        val neighbors = arrayOf(-1 to -1, 0 to -1, 1 to -1, -1 to 0, 1 to 0, -1 to 1, 0 to 1, 1 to 1)
        val maxIterations = rows * cols * 4
        var iterations = 0

        while (open.isNotEmpty()) {
            if (iterations++ > maxIterations) return null
            val current = open.poll()
            if (current.x == ex && current.y == ey) {
                val path = mutableListOf(Pair(current.x, current.y))
                var k = key(current.x, current.y)
                while (cameFrom.containsKey(k)) {
                    val prev = cameFrom.getValue(k)
                    path.add(0, Pair((prev / 100000L).toInt(), (prev % 100000L).toInt()))
                    k = prev
                }
                return path
            }
            val currentG = gScore[key(current.x, current.y)] ?: continue
            for ((dx, dy) in neighbors) {
                val nx = current.x + dx
                val ny = current.y + dy
                if (!passable(nx, ny)) continue
                if (dx != 0 && dy != 0) {
                    // Empêche de "couper un coin" de terre en diagonale : les deux cases
                    // orthogonales adjacentes au mouvement doivent aussi être praticables.
                    if (!passable(current.x + dx, current.y) || !passable(current.x, current.y + dy)) continue
                }
                val dist = if (dx != 0 && dy != 0) 1.4142 else 1.0
                // Le coût du déplacement dépend de la case de destination : pénalise les
                // hauts-fonds sans les rendre totalement infranchissables (sauf la terre).
                val moveCost = dist * cost[ny][nx]
                val tentativeG = currentG + moveCost
                val nk = key(nx, ny)
                if (tentativeG < (gScore[nk] ?: Double.MAX_VALUE)) {
                    gScore[nk] = tentativeG
                    cameFrom[nk] = key(current.x, current.y)
                    open.add(Node(nx, ny, tentativeG + heuristic(nx, ny)))
                }
            }
        }
        return null
    }

    /**
     * Lisse le chemin : depuis chaque point, saute directement au point le plus lointain atteignable
     * en ligne droite SANS toucher la terre (vérifié case par case sur la grille). Donne une route
     * bien plus droite que le chemin brut en escalier, tout en garantissant qu'aucun segment
     * ne traverse le jaune.
     */
    private fun straightenPath(path: List<Pair<Int, Int>>, cost: Array<DoubleArray>): List<Pair<Int, Int>> {
        if (path.size <= 2) return path
        val result = mutableListOf(path.first())
        var currentIndex = 0
        while (currentIndex < path.size - 1) {
            var farthest = currentIndex + 1
            val (x0, y0) = path[currentIndex]
            for (candidate in path.size - 1 downTo currentIndex + 1) {
                val (x1, y1) = path[candidate]
                if (lineOfSightClear(cost, x0, y0, x1, y1)) {
                    farthest = candidate
                    break
                }
            }
            result.add(path[farthest])
            currentIndex = farthest
        }
        return result
    }

    /** Vrai si le segment ne traverse aucune case de terre (parcours de Bresenham sur la grille). */
    private fun lineOfSightClear(cost: Array<DoubleArray>, x0: Int, y0: Int, x1: Int, y1: Int): Boolean {
        var x = x0
        var y = y0
        val dx = Math.abs(x1 - x0)
        val dy = -Math.abs(y1 - y0)
        val sx = if (x0 < x1) 1 else -1
        val sy = if (y0 < y1) 1 else -1
        var err = dx + dy
        while (true) {
            if (!cost[y][x].isFinite()) return false
            if (x == x1 && y == y1) return true
            val e2 = 2 * err
            val stepX = e2 >= dy
            val stepY = e2 <= dx
            if (stepX && stepY) {
                // Pas en diagonale : les deux cases orthogonales voisines ne doivent pas être de la terre
                if (!cost[y][x + sx].isFinite() || !cost[y + sy][x].isFinite()) return false
            }
            if (stepX) {
                err += dy
                x += sx
            }
            if (stepY) {
                err += dx
                y += sy
            }
        }
    }

    /** Filet de sécurité si le chemin lissé reste très long (côte très découpée) : réduction régulière. */
    private fun capWaypoints(path: List<Pair<Int, Int>>, maxPoints: Int): List<Pair<Int, Int>> {
        if (path.size <= maxPoints) return path
        val step = path.size.toDouble() / maxPoints
        val result = mutableListOf<Pair<Int, Int>>()
        var i = 0.0
        while (i < path.size) {
            result.add(path[i.toInt()])
            i += step
        }
        if (result.last() != path.last()) result.add(path.last())
        return result
    }
}
