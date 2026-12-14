package io.github.tan90degrees.roadlens

import java.io.*
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import kotlin.math.*

internal enum class Backend { NPU, GPU, NNAPI, CPU }

internal fun candidates(gpu:Boolean, npu:Boolean, onnx:Boolean) = buildList {
    if(npu) add(Backend.NPU)
    if(gpu) add(Backend.GPU)
    if(npu && onnx) add(Backend.NNAPI)
    add(Backend.CPU)
}

internal interface Runner: AutoCloseable {
    fun run(rgb:FloatArray):Array<FloatArray>
}

internal class Pipeline(
    private val label:String,
    private val order:List<Backend>,
    private val create:(Backend)->Runner
):AutoCloseable {
    private var index=0
    private var runner:Runner?=null
    private val failures=mutableListOf<String>()
    var report="$label · 尚未推理"
        private set
    fun run(rgb:FloatArray):Array<FloatArray> {
        while(true) {
            val target=order[index]
            try {
                val instance=runner ?: create(target).also { runner=it }
                val start=System.nanoTime()
                val result=instance.run(rgb)
                val ms=(System.nanoTime()-start)/1_000_000
                val tag=when(target) {
                    Backend.NNAPI -> "NNAPI（分配未知）"
                    Backend.CPU -> "CPU"
                    else -> "$target 委托"
                }
                report="$label · $tag · $ms ms" + failures.joinToString("") { "\n$it" }
                return result
            } catch(e:Throwable) {
                if(e !is Exception && e !is LinkageError) throw e
                val stage=if(runner==null) "初始化" else "执行"
                val reason=(e.message ?: e.javaClass.simpleName).replace('\n',' ').take(154)
                failures.add("$target ${stage}失败 · $reason")
                close()
                if(++index==order.size) throw IllegalStateException(label+" · "+failures.joinToString(" / "),e)
            }
        }
    }
    override fun close() {
        runCatching { runner?.close() }
        runner=null
    }
}

// The plan contains only graph structure. Insert the downloaded ONNX constants
// into LiteRT tensor buffers, including OIHW -> OHWI transposition.
internal fun assembleTraffic(onnx:ByteArray, plan:InputStream):ByteArray {
    DataInputStream(BufferedInputStream(GZIPInputStream(plan))).use { input ->
        val size=input.readInt()
        val count=input.readInt()
        require(size in 1..16_000_000 && count in 1..500)
        val expected=ByteArray(32).also { input.readFully(it) }
        val steps=List(count) { IntArray(5) { input.readInt() } }
        val graph=ByteArray(size).also { input.readFully(it) }
        for((src,dst,outer,channels,area) in steps) {
            if(channels==1 || area==1) {
                System.arraycopy(onnx,src,graph,dst,outer*channels*area*4)
            } else {
                var to=dst
                for(o in 0 until outer) for(i in 0 until area) for(c in 0 until channels) {
                    val from=src+4*((o*channels+c)*area+i)
                    graph[to++]=onnx[from]
                    graph[to++]=onnx[from+1]
                    graph[to++]=onnx[from+2]
                    graph[to++]=onnx[from+3]
                }
            }
        }
        require(MessageDigest.isEqual(expected,MessageDigest.getInstance("SHA-256").digest(graph))) {
            "外置权重与转换方案不匹配，请重新下载"
        }
        return graph
    }
}

internal object Heads {
    // Keep the original postprocessing contract [1,12,6300]. Decode DFL only for candidates.
    fun traffic(head:FloatArray):FloatArray {
        val n=6300
        require(head.size==n*72)
        val result=FloatArray(n*12)
        fun distance(offset:Int):Float {
            var peak=Float.NEGATIVE_INFINITY
            for(i in 0..15) peak=max(peak,head[offset+i])
            var total=0f
            var sum=0f
            for(i in 0..15) {
                val v=exp(head[offset+i]-peak)
                total+=v
                sum+=v*i
            }
            return sum/total
        }
        var k=0
        for(stride in intArrayOf(8,16,32)) {
            for(y in 0 until 480/stride) for(x in 0 until 640/stride) {
                val i=k++
                val p=i*72
                var peak=Float.NEGATIVE_INFINITY
                for(c in 0..7) peak=max(peak,head[p+64+c])
                if(peak < -.5f) continue
                for(c in 0..7) result[(4+c)*n+i]=1f/(1f+exp(-head[p+64+c]))
                val l=distance(p); val t=distance(p+16)
                val r=distance(p+32); val b=distance(p+48)
                result[i]=(x+.5f+(r-l)/2)*stride
                result[n+i]=(y+.5f+(b-t)/2)*stride
                result[2*n+i]=(l+r)*stride
                result[3*n+i]=(t+b)*stride
            }
        }
        return result
    }

    private val labels=mapOf(2 to "car",5 to "bus",7 to "truck",9 to "traffic light")
    fun road(outputs:Array<FloatArray>):List<Pair<Box,Pair<String,Float>>> {
        val boxes=outputs.single { it.size==19206*4 }
        val scores=outputs.single { it.size==19206*90 }
        val rows=mutableListOf<Pair<Box,Pair<String,Float>>>()
        var index=0
        for(grid in intArrayOf(40,20,10,5,3)) {
            for(y in 0 until grid) for(x in 0 until grid) for(a in 0..8) {
                val i=index++
                var cls=2
                val offset=i*90
                for(c in labels.keys) if(scores[offset+c]>scores[offset+cls]) cls=c
                val score=scores[offset+cls]
                if(!score.isFinite() || score !in .28f..1f) continue
                if((0..89).any { scores[offset+it]>score }) continue
                val scale=3f/grid*2f.pow((a/3)/3f)
                val ratio=when(a%3) { 1 -> sqrt(2f); 2 -> sqrt(.5f); else -> 1f }
                val aw=scale*ratio; val ah=scale/ratio
                val cx=(x+.5f)/grid+boxes[i*4+1]*aw
                val cy=(y+.5f)/grid+boxes[i*4]*ah
                val hw=aw*exp(boxes[i*4+3])/2
                val hh=ah*exp(boxes[i*4+2])/2
                val left=max(0f,cx-hw); val right=min(1f,cx+hw)
                val top=max(0f,cy-hh); val bottom=min(1f,cy+hh)
                if(right>left && bottom>top)
                    rows.add(Box((left+right)/2,(top+bottom)/2,right-left,bottom-top) to
                        (labels.getValue(cls) to score))
            }
        }
        val kept=mutableListOf<Pair<Box,Pair<String,Float>>>()
        for(row in rows.sortedByDescending { it.second.second }) {
            if(kept.none { it.second.first==row.second.first && it.first.overlap(row.first)>.5f }) kept.add(row)
            if(kept.size==24) break
        }
        return kept
    }
}
