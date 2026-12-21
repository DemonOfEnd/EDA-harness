package eh.harness

/** Geometry for the fixed EH-Tutorial/1 LEF and OpenROAD's Manhattan DEF subset, in 1 nm units. */
internal object TutorialLayout {
    const val VERSION = "eh-tutorial-def-1"
    private const val HALF_WIDTH = 70
    private val terminals = mapOf(
        "A" to setOf("PIN A","x0 A"), "Y" to setOf("PIN Y","x3 Y"), "stage0" to setOf("x0 Y","x1 A"),
        "stage1" to setOf("x1 Y","x2 A"), "stage2" to setOf("x2 Y","x3 A"))
    private val space = Regex("\\s+")
    private val component = Regex("""- (x[0-3]) EHINV \+ PLACED \( (\d+) (\d+) \) (N|FN|S|FS)""")
    private val pin = Regex("""- ([AY]) \+ NET ([AY]) \+ DIRECTION (INPUT|OUTPUT) \+ USE SIGNAL \+ PORT """ +
            """\+ LAYER metal([23]) \( -70 -70 \) \( 70 70 \) \+ PLACED \( (\d+) (\d+) \) N""")
    private val net = Regex("""- (\w+) \( ((?:PIN|x[0-3]) [AY]) \) \( ((?:PIN|x[0-3]) [AY]) \) \+ USE SIGNAL""")
    private val via = Regex("""metal([12]) \( (\d+) (\d+) \) (V12|V23)""")
    private val wire = Regex("""metal([1-3]) \( (\d+) (\d+)(?: (0|70))? \) \( (\*|\d+) (\*|\d+)(?: (0|70))? \)""")
    private val guideBox = Regex("""(\d+) (\d+) (\d+) (\d+) metal([1-3])""")

    /** A via connects two layers within a single square. Ordinary shapes occupy one layer. */
    private data class Shape(val layers: Int, val left: Int, val bottom: Int, val right: Int, val top: Int) {
        init {
            require(left in 0 until right && bottom in 0 until top && right <= 40000 && top <= 40000)
            require(listOf(left,bottom,right,top).all { it%5 == 0 })
        }
        fun touches(b: Shape) = layers and b.layers != 0 && left <= b.right && right >= b.left &&
            bottom <= b.top && top >= b.bottom
    }

    private fun layer(n: String) = 1 shl (n.toInt()-1)
    private fun point(s: String) = s.toInt().also { require(it in 0..40000) }
    private fun square(layers: Int, x: Int, y: Int) =
        Shape(layers,x-HALF_WIDTH,y-HALF_WIDTH,x+HALF_WIDTH,y+HALF_WIDTH)

    private fun conductor(part: String): Shape {
        via.matchEntire(part)?.let { match ->
            val (level,x,y,type) = match.destructured
            require(type == if (level == "1") "V12" else "V23")
            return square(layer(level)*3,point(x),point(y))
        }
        val (level,firstX,firstY,ext1,nextX,nextY,ext2) = requireNotNull(wire.matchEntire(part)).destructured
        val x = point(firstX)
        val y = point(firstY)
        val u = if (nextX == "*") x else point(nextX)
        val v = if (nextY == "*") y else point(nextY)
        require((x == u) xor (y == v))
        val start = ext1.toIntOrNull() ?: HALF_WIDTH
        val end = ext2.toIntOrNull() ?: HALF_WIDTH
        val low = if (x < u || y < v) start else end
        val high = if (x < u || y < v) end else start
        return if (x == u) Shape(layer(level),x-HALF_WIDTH,minOf(y,v)-low,x+HALF_WIDTH,maxOf(y,v)+high)
        else Shape(layer(level),minOf(x,u)-low,y-HALF_WIDTH,maxOf(x,u)+high,y+HALF_WIDTH)
    }

    private fun contacts(cells: List<String>, pins: List<String>): Map<String,Shape> {
        val result = mutableMapOf<String,Shape>()
        val sites = mutableListOf<Pair<Int,Int>>()
        for (line in cells) {
            val (id,px,py,orient) = requireNotNull(component.matchEntire(line)).destructured
            val x = point(px)
            val y = point(py)
            require(x in 4000..34000 && x%400 == 0 && y in 4000..32000 && y%4000 == 0)
            require(sites.none { (a,b) -> b == y && kotlin.math.abs(x-a) < 2000 })
            sites += x to y
            val mirrored = orient == "FN" || orient == "S"
            require((orient == "N" || orient == "FN") == (y%8000 == 4000))
            // A and Y rectangles are symmetric about the horizontal center of this cell.
            for (p in listOf("A","Y")) {
                val left = x + if ((p == "A") xor mirrored) 100 else 1300
                require(result.put("$id $p",Shape(1,left,y+1650,left+600,y+2350)) == null)
            }
        }
        for (line in pins) {
            val (id,signal,direction,level,px,py) = requireNotNull(pin.matchEntire(line)).destructured
            require(id == signal && direction == if (id == "A") "INPUT" else "OUTPUT")
            val x = point(px)
            val y = point(py)
            val edge = if (level == "2") y else x
            require(edge == HALF_WIDTH || edge == 40000-HALF_WIDTH)
            require(result.put("PIN $id",square(layer(level),x,y)) == null)
        }
        return result
    }

    private fun guides(raw: String): Map<String,List<Shape>> {
        val lines = raw.lineSequence().map { it.trim().replace(space," ") }.filter { it.isNotEmpty() }.iterator()
        fun next(): String = if (lines.hasNext()) lines.next() else throw IllegalArgumentException("Incomplete guide")
        val result = mutableMapOf<String,List<Shape>>()
        while (lines.hasNext()) {
            val name = next()
            require(name in terminals && name !in result && next() == "(")
            val boxes = mutableListOf<Shape>()
            while (true) {
                val line = next()
                if (line == ")") break
                val (x,y,u,v,level) = requireNotNull(guideBox.matchEntire(line)).destructured
                boxes += Shape(layer(level),point(x),point(y),point(u),point(v))
            }
            require(boxes.isNotEmpty())
            result[name] = boxes
        }
        require(result.keys == terminals.keys)
        return result
    }

    private fun connected(shapes: List<Shape>): Boolean {
        val rest = shapes.toMutableSet()
        val todo = ArrayDeque<Shape>()
        todo.add(shapes.first())
        rest.remove(shapes.first())
        while (todo.isNotEmpty()) {
            val shape = todo.removeFirst()
            val adjacent = rest.filter { it.touches(shape) }
            todo.addAll(adjacent)
            rest.removeAll(adjacent.toSet())
        }
        return rest.isEmpty()
    }

    fun valid(def: String, guide: String): Boolean = try {
        require(def.length <= 65536 && guide.length <= 65536)
        val rows = def.trim().replace(space," ").split(';').map(String::trim)
        val offset = rows.indexOf("COMPONENTS 4")
        require(offset >= 4 && rows.size == offset+15 && rows[offset+5] == "END COMPONENTS PINS 2" &&
            rows[offset+8] == "END PINS NETS 5" && rows.last() == "END NETS END DESIGN")
        val headers = rows.take(offset).filterNot {
            it.startsWith("ROW ") || it.startsWith("TRACKS ") || it.startsWith("GCELLGRID ") ||
                it == "DIVIDERCHAR \"/\"" || it == "BUSBITCHARS \"[]\""
        }
        require(headers == listOf("VERSION 5.8","DESIGN chain","UNITS DISTANCE MICRONS 1000",
            "DIEAREA ( 0 0 ) ( 40000 40000 )"))
        val pads = contacts(rows.subList(offset+1,offset+5),rows.subList(offset+6,offset+8))
        val corridors = guides(guide)
        val seen = mutableSetOf<String>()
        val metal = mutableListOf<Shape>()
        for (line in rows.subList(offset+9,offset+14)) {
            val parts = line.split(" + ROUTED ")
            require(parts.size == 2)
            val (name,a,b) = requireNotNull(net.matchEntire(parts.first())).destructured
            require(terminals[name] == setOf(a,b) && seen.add(name))
            val shapes = listOf(requireNotNull(pads[a]),requireNotNull(pads[b]))
            require(shapes.all { pad -> corridors.getValue(name).any { it.touches(pad) } })
            val routes = parts.last().split(" NEW ")
            require(routes.size <= 128)
            val all = shapes + routes.map(::conductor)
            require(connected(all) && all.none { shape -> metal.any { it.touches(shape) } })
            metal.addAll(all)
        }
        seen == terminals.keys
    } catch (_: IllegalArgumentException) {
        false
    }
}
