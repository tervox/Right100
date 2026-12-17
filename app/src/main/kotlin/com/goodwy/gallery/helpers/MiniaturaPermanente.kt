package com.goodwy.gallery.helpers

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.goodwy.gallery.extensions.TrashStore
import java.io.File
import java.io.FileOutputStream

/**
 * Miniaturas permanentes em filesDir, SEM teto de tamanho.
 *
 * filesDir porque o Android NUNCA apaga essa pasta por conta propria, nem com o aparelho
 * cheio. A saida e' manual: o botao "Limpar cache" do app (SettingsActivity.setupClearCache
 * chama MiniaturaPermanente.limparTudo) ou "limpar dados".
 *
 * Nao e' o cache do Glide: aquele e' LRU com teto de 250 MB e nao permite apagar a miniatura
 * de uma midia so'. Aqui cada midia tem um arquivo proprio - e' isso que permite saber de
 * quem ele e' e apagar so' o que saiu de vez.
 *
 *   /storage/emulated/0/DCIM/a.mp4  ->  files/miniaturas/v1/storage/emulated/0/DCIM/a.mp4@1730.webp
 *
 * WebP q80 320 px: ~15 KB por midia (100 mil midias = ~1,5 GB).
 */
object MiniaturaPermanente {

    private const val VERSAO = "v3"
    private const val QUALIDADE = 80
    private const val QUALIDADE_FUNDO = 100
    // Forca do desfoque do fundo, em pixels na resolucao de trabalho (~320-360).
    // 66 = aparencia do BestGallery (quase uniforme). 40 = medio. 24 = sutil.
    private const val LARGURA_FUNDO = 240
    private const val RAIO_FUNDO = 30
    private const val SUFIXO_FUNDO = ".fundo11"
    private val REGEX_FUNDO = Regex("\\.fundo\\d*\\.webp$")
    private val REGEX_ARQUIVO_CACHE = Regex(".+@\\d+(?:\\.fundo\\d*)?\\.webp$")

    private var limpezaVersaoFeita = false
    // A pasta da versao so e' criada uma vez por processo; a escrita garante o caminho.
    private var pastaVersaoCriada = false

    // Fundos do visualizador ficam numa pasta propria: trocar a versao da grade nao os apaga.
    private fun fundosRaiz(context: Context): File {
        val pasta = File(context.filesDir, "fundos")
        pasta.mkdirs()
        return pasta
    }

    private fun raiz(context: Context): File {
        val base = File(context.filesDir, "miniaturas")
        val atual = File(base, VERSAO)
        if (!pastaVersaoCriada) {
            atual.mkdirs()
            pastaVersaoCriada = true
        }
        // VERSAO bumpada: WebPs antigos (frame do MediaStore) causavam swap.
        // Apaga a arvore de versoes anteriores uma unica vez.
        if (!limpezaVersaoFeita) {
            limpezaVersaoFeita = true
            try {
                base.listFiles()?.forEach { f ->
                    if (f.isDirectory && f.name != VERSAO && f.name.matches(Regex("v\\d+"))) {
                        try { f.deleteRecursively() } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {}
        }
        return atual
    }

    private fun arquivoPara(context: Context, mediaPath: String, mtime: Long): File {
        val relativo = mediaPath.trimStart('/')
        val nome = relativo.substringAfterLast('/')
        val pasta = relativo.substringBeforeLast('/', "")
        val destino = File(File(raiz(context), pasta), nome + "@" + mtime + ".webp")
        destino.parentFile?.mkdirs()
        return destino
    }

    // Diagnostico (so leitura): quanto ocupa o cache, quanto e de fundo e quanto e de midia que nao existe mais.
    fun resumoCache(context: Context, rotulo: String) {
        try {
            val base = raiz(context)
            var total = 0L
            var arquivos = 0
            var fundos = 0L
            var orfas = 0
            var orfasBytes = 0L
            val pilha = ArrayDeque<File>()
            pilha.addLast(base)
            while (pilha.isNotEmpty()) {
                val pasta = pilha.removeLast()
                val filhos = pasta.listFiles() ?: continue
                for (f in filhos) {
                    if (f.isDirectory) {
                        pilha.addLast(f)
                        continue
                    }
                    total += f.length()
                    arquivos++
                    if (!f.name.endsWith(".webp")) continue
                    if (f.name.endsWith(SUFIXO_FUNDO + ".webp")) fundos += f.length()
                    val semExt = f.name.removeSuffix(".webp").removeSuffix(SUFIXO_FUNDO)
                    val corte = semExt.lastIndexOf('@')
                    if (corte <= 0) continue
                    val relPasta = pasta.absolutePath.removePrefix(base.absolutePath).trim('/')
                    val midia = "/" + (if (relPasta.isEmpty()) "" else relPasta + "/") + semExt.substring(0, corte)
                    if (!File(midia).exists()) {
                        orfas++
                        orfasBytes += f.length()
                    }
                }
            }
            com.goodwy.gallery.extensions.Right100Diag.add(
                "cache " + rotulo + ": total=" + (total / 1048576) + "MB arquivos=" + arquivos +
                    " fundos=" + (fundos / 1048576) + "MB orfas=" + orfas + " (" + (orfasBytes / 1048576) + "MB)"
            )
        } catch (_: Exception) {
        }
    }

    /**
     * false se o volume do caminho nao esta' acessivel agora (cartao SD ejetado, OTG removido,
     * permissao perdida). Nesses casos File.isFile devolve false para TUDO, e a limpeza de
     * orfas apagava as miniaturas de midias que continuam existindo.
     */
    private fun volumeAcessivel(caminho: String, cache: HashMap<String, Boolean>): Boolean {
        val raizVolume = if (caminho.startsWith("/storage/")) {
            "/storage/" + caminho.removePrefix("/storage/").substringBefore('/')
        } else {
            try { Environment.getExternalStorageDirectory().absolutePath } catch (_: Exception) { "/storage/emulated/0" }
        }
        return cache.getOrPut(raizVolume) {
            try {
                val itens = File(raizVolume).list()
                itens != null && itens.isNotEmpty()
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun mtimeDe(mediaPath: String): Long = try {
        val original = File(mediaPath)
        if (original.isFile) original.lastModified() else 0L
    } catch (_: Exception) {
        0L
    }

    fun existente(context: Context, mediaPath: String): File? {
        if (mediaPath.startsWith("content://")) return null
        val mtime = mtimeDe(mediaPath)
        if (mtime <= 0L) return null
        val f = arquivoPara(context, mediaPath, mtime)
        return if (f.isFile && f.length() > 0L) f else null
    }

    // ------------------------------------------------------- fundo desfocado

    private fun arquivoFundo(context: Context, mediaPath: String, mtime: Long): File {
        val base = arquivoPara(context, mediaPath, mtime)
        val relativo = base.relativeTo(raiz(context)).path.removeSuffix(".webp") + SUFIXO_FUNDO + ".webp"
        val destino = File(fundosRaiz(context), relativo)
        destino.parentFile?.mkdirs()
        return destino
    }

    /** Fundo desfocado ja' gravado, ou null se ainda nao existe (ou a midia mudou). */
    fun existenteFundo(context: Context, mediaPath: String): File? {
        if (mediaPath.startsWith("content://")) return null
        val mtime = mtimeDe(mediaPath)
        if (mtime <= 0L) return null
        val f = arquivoFundo(context, mediaPath, mtime)
        return if (f.isFile && f.length() > 0L) f else null
    }

    /**
     * Gera e grava o fundo desfocado a partir da miniatura. Sempre chamado pela
     * FilaMiniaturas, em thread de prioridade minima: nunca na thread principal e nunca
     * no visualizador. E' isso que tira o desfoque do caminho da troca de foto.
     */
    fun guardarFundo(context: Context, mediaPath: String, fonte: Bitmap, larguraAlvo: Int): Boolean {
        if (mediaPath.startsWith("content://") || fonte.isRecycled) {
            com.goodwy.gallery.extensions.Right100Diag.add("fundo nao gravado: origem invalida " + mediaPath.substringAfterLast('/'))
            return false
        }
        if (fonte.width <= 0 || fonte.height <= 0) {
            com.goodwy.gallery.extensions.Right100Diag.add("fundo nao gravado: bitmap vazio " + mediaPath.substringAfterLast('/'))
            return false
        }
        val mtime = mtimeDe(mediaPath)
        if (mtime <= 0L) {
            com.goodwy.gallery.extensions.Right100Diag.add("fundo nao gravado: sem data (mtime=0) " + mediaPath.substringAfterLast('/'))
            return false
        }

        val destino = arquivoFundo(context, mediaPath, mtime)
        if (destino.isFile && destino.length() > 0L) return true

        var borrado: Bitmap? = null
        try {
            val largura = LARGURA_FUNDO
            // Aspecto da TELA, nao da foto. O BestGallery decodifica a foto
            // cobrindo a view (CENTER_OUTSIDE) e so' depois divide por 3: o
            // fundo fica sempre com o aspecto da tela e a ampliacao final e'
            // sempre 3,0x, em qualquer formato de foto. Antes o fundo herdava
            // o aspecto da foto - numa 3:4 era ampliado 4,7x e o desfoque saia
            // 57% mais forte que o dele.
            val altura = alturaDoFundo(context, largura)
            val recorte = recortarParaAspecto(fonte, largura, altura)

            // Sigma identico ao do BestGallery. Ele usa Stack Blur raio 60,
            // cujo kernel triangular equivale a duas caixas de largura 61:
            //   2 * ((61^2 - 1) / 12) = 620  ->  sigma 24,9 px.
            // desfocar() faz quatro passadas (h,v,h,v), ou seja duas caixas
            // por eixo. Com raio 30 a largura da caixa e' 61 e o sigma bate
            // exatamente. Com raio 60 (o que estava aqui) o sigma era 49,4:
            // o dobro do BestGallery, e o degrade ficava lavado.
            val passo = RAIO_FUNDO
            var atual: Bitmap = Bitmap.createScaledBitmap(recorte, largura, altura, true)
            if (recorte !== fonte) recorte.recycle()
            repeat(1) {
                val proximo = desfocar(atual, passo)
                if (atual !== fonte) atual.recycle()
                atual = proximo
            }
            borrado = atual
            if (gravarArquivo(destino, atual, QUALIDADE_FUNDO)) {
                apagarFundosAntigos(destino)
                return true
            }
            return false
        } catch (_: Exception) {
            return false
        } finally {
            val b = borrado
            try {
                if (b != null && !b.isRecycled) b.recycle()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Altura do fundo no aspecto da tela. A largura e' fixa, entao a ampliacao
     * do centerCrop passa a ser sempre a mesma (limitada pela largura) e o
     * desfoque na tela deixa de depender do formato da foto.
     */
    private fun alturaDoFundo(context: Context, largura: Int): Int {
        return try {
            val dm = context.resources.displayMetrics
            if (dm.widthPixels <= 0 || dm.heightPixels <= 0) return largura
            (largura.toFloat() * dm.heightPixels / dm.widthPixels).toInt().coerceAtLeast(1)
        } catch (_: Exception) {
            largura
        }
    }

    /** Recorta no aspecto alvo pelo centro, como o centerCrop do Glide. */
    private fun recortarParaAspecto(fonte: Bitmap, largura: Int, altura: Int): Bitmap {
        if (largura <= 0 || altura <= 0) return fonte
        val alvo = altura.toFloat() / largura
        val real = fonte.height.toFloat() / fonte.width
        val r: IntArray = if (real > alvo) {
            val nova = (fonte.width * alvo).toInt().coerceIn(1, fonte.height)
            intArrayOf(0, (fonte.height - nova) / 2, fonte.width, nova)
        } else {
            val nova = (fonte.height / alvo).toInt().coerceIn(1, fonte.width)
            intArrayOf((fonte.width - nova) / 2, 0, nova, fonte.height)
        }
        return try {
            Bitmap.createBitmap(fonte, r[0], r[1], r[2], r[3])
        } catch (_: Exception) {
            fonte
        }
    }

    private fun apagarFundosAntigos(destino: File) {
        try {
            val base = destino.name.substringBeforeLast('@')
            destino.parentFile?.listFiles()?.forEach { irmao ->
                if (irmao != destino && irmao.name.startsWith(base + "@") && irmao.name.contains(".fundo") && irmao.name.endsWith(".webp")) {
                    irmao.delete()
                }
            }
        } catch (_: Exception) {
        }
    }

    /**
     * Media de caixa em duas passadas por eixo. Nao usa RenderScript, nao usa biblioteca
     * externa e nao exige bitmap mutavel (le os pixels, calcula, devolve um bitmap novo).
     */
    private fun desfocar(origem: Bitmap, raio: Int): Bitmap {
        val largura = origem.width
        val altura = origem.height
        val total = largura * altura
        val pixels = IntArray(total)
        origem.getPixels(pixels, 0, largura, 0, 0, largura, altura)

        val r = raio.coerceIn(1, (minOf(largura, altura) / 2).coerceAtLeast(1))
        val temporario = IntArray(total)

        desfocarEixo(pixels, temporario, largura, altura, r, true)
        desfocarEixo(temporario, pixels, largura, altura, r, false)
        desfocarEixo(pixels, temporario, largura, altura, r, true)
        desfocarEixo(temporario, pixels, largura, altura, r, false)

        val saida = Bitmap.createBitmap(largura, altura, Bitmap.Config.ARGB_8888)
        saida.setPixels(pixels, 0, largura, 0, 0, largura, altura)
        return saida
    }

    private fun desfocarEixo(entrada: IntArray, saida: IntArray, largura: Int, altura: Int, raio: Int, horizontal: Boolean) {
        val janela = raio * 2 + 1
        if (horizontal) {
            for (y in 0 until altura) {
                val base = y * largura
                var a = 0
                var r = 0
                var g = 0
                var b = 0
                for (i in -raio..raio) {
                    val c = entrada[base + i.coerceIn(0, largura - 1)]
                    a += (c ushr 24) and 0xFF
                    r += (c ushr 16) and 0xFF
                    g += (c ushr 8) and 0xFF
                    b += c and 0xFF
                }
                for (x in 0 until largura) {
                    saida[base + x] = ((a / janela) shl 24) or ((r / janela) shl 16) or ((g / janela) shl 8) or (b / janela)
                    val sai = entrada[base + (x - raio).coerceIn(0, largura - 1)]
                    val entra = entrada[base + (x + raio + 1).coerceIn(0, largura - 1)]
                    a += ((entra ushr 24) and 0xFF) - ((sai ushr 24) and 0xFF)
                    r += ((entra ushr 16) and 0xFF) - ((sai ushr 16) and 0xFF)
                    g += ((entra ushr 8) and 0xFF) - ((sai ushr 8) and 0xFF)
                    b += (entra and 0xFF) - (sai and 0xFF)
                }
            }
        } else {
            for (x in 0 until largura) {
                var a = 0
                var r = 0
                var g = 0
                var b = 0
                for (i in -raio..raio) {
                    val c = entrada[i.coerceIn(0, altura - 1) * largura + x]
                    a += (c ushr 24) and 0xFF
                    r += (c ushr 16) and 0xFF
                    g += (c ushr 8) and 0xFF
                    b += c and 0xFF
                }
                for (y in 0 until altura) {
                    saida[y * largura + x] = ((a / janela) shl 24) or ((r / janela) shl 16) or ((g / janela) shl 8) or (b / janela)
                    val sai = entrada[(y - raio).coerceIn(0, altura - 1) * largura + x]
                    val entra = entrada[(y + raio + 1).coerceIn(0, altura - 1) * largura + x]
                    a += ((entra ushr 24) and 0xFF) - ((sai ushr 24) and 0xFF)
                    r += ((entra ushr 16) and 0xFF) - ((sai ushr 16) and 0xFF)
                    g += ((entra ushr 8) and 0xFF) - ((sai ushr 8) and 0xFF)
                    b += (entra and 0xFF) - (sai and 0xFF)
                }
            }
        }
    }

    fun guardar(context: Context, mediaPath: String, bmp: Bitmap): Boolean {
        if (mediaPath.startsWith("content://") || bmp.isRecycled) return false
        val mtime = mtimeDe(mediaPath)
        if (mtime <= 0L) return false

        val destino = arquivoPara(context, mediaPath, mtime)
        if (destino.isFile && destino.length() > 0L) return true

        if (gravarArquivo(destino, bmp, QUALIDADE, comPerda = true)) {
            apagarVersoesAntigas(destino)
            return true
        }
        return false
    }

    private fun gravarArquivo(destino: File, bmp: Bitmap, qualidade: Int, comPerda: Boolean = false): Boolean {
        // .tmp e so' depois renomeia: se o app morrer no meio da escrita, nunca fica um
        // arquivo truncado sendo servido como valido. O nome do .tmp e' unico por gravacao.
        val tmp = File(destino.parentFile, destino.name + "." + System.nanoTime() + ".tmp")
        return try {
            FileOutputStream(tmp).use { saida -> comprimir(bmp, saida, qualidade, comPerda) }
            if (tmp.length() > 0L && tmp.renameTo(destino)) {
                true
            } else {
                tmp.delete()
                false
            }
        } catch (_: Exception) {
            try { tmp.delete() } catch (_: Exception) {}
            false
        }
    }

    private fun comprimir(bmp: Bitmap, saida: FileOutputStream, qualidade: Int, comPerda: Boolean = false) {
        if (comPerda) {
            // Miniatura da grade: com perda, qualidade 80 (arquivo bem menor, quase igual ao olho).
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                bmp.compress(Bitmap.CompressFormat.WEBP_LOSSY, qualidade, saida)
            } else {
                @Suppress("DEPRECATION")
                bmp.compress(Bitmap.CompressFormat.WEBP, qualidade, saida)
            }
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            bmp.compress(Bitmap.CompressFormat.WEBP_LOSSLESS, qualidade, saida)
        } else {
            @Suppress("DEPRECATION")
            bmp.compress(Bitmap.CompressFormat.WEBP, qualidade, saida)
        }
    }

    private fun apagarVersoesAntigas(destino: File) {
        try {
            val base = destino.name.substringBeforeLast('@')
            destino.parentFile?.listFiles()?.forEach { irmao ->
                // Nao mexe no fundo: ele tem a mesma base e seria apagado junto. Quem
                // remove fundo velho e' o apagarFundosAntigos / o limparOrfas.
                val ehFundo = irmao.name.endsWith(SUFIXO_FUNDO + ".webp")
                if (irmao != destino && !ehFundo && irmao.name.startsWith(base + "@")) irmao.delete()
            }
        } catch (_: Exception) {
        }
    }

    /**
     * Apaga miniaturas de midias que sumiram DE VEZ. Se a midia esta' na lixeira, mantem -
     * restaurar continua instantaneo. Consulta as duas lixeiras conhecidas do app: a privada
     * (files/.trash) e a publica (.right100_trash).
     */
    private fun modificadosNoMediaStore(context: Context): HashMap<String, Long>? {
        val uri = MediaStore.Files.getContentUri("external")
        val projecao = arrayOf(
            MediaStore.Files.FileColumns.DATA,
            MediaStore.Files.FileColumns.DATE_MODIFIED
        )
        val cursor = try {
            context.contentResolver.query(uri, projecao, null, null, null)
        } catch (_: Exception) {
            null
        } ?: return null

        val modificados = HashMap<String, Long>()
        var colunasValidas = true
        cursor.use { c ->
            val colunaCaminho = c.getColumnIndex(MediaStore.Files.FileColumns.DATA)
            val colunaData = c.getColumnIndex(MediaStore.Files.FileColumns.DATE_MODIFIED)
            if (colunaCaminho < 0 || colunaData < 0) {
                colunasValidas = false
            } else {
                while (c.moveToNext()) {
                    val caminho = try {
                        if (c.isNull(colunaCaminho)) null else c.getString(colunaCaminho)
                    } catch (_: Exception) {
                        null
                    } ?: continue
                    val data = try { c.getLong(colunaData) } catch (_: Exception) { 0L }
                    modificados[caminho] = data
                }
            }
        }
        return if (colunasValidas) modificados else null
    }

    private data class ResultadoOrfas(
        val removidos: Int,
        val checados: Int,
        val bytesRemovidos: Long
    )

    fun limparOrfas(context: Context, limite: Int = 800): Int =
        limparOrfasDetalhado(context, limite).removidos

    /**
     * Mesmo trabalho do limparOrfas, mas devolve tambem quantos arquivos foram CHECADOS:
     * e' isso que diz se a passada percorreu a arvore inteira ou parou no limite. O
     * limparOrfasCompleto usa isso para saber quando parar de repetir.
     */
    private fun limparOrfasDetalhado(
        context: Context,
        limite: Int = 800,
        modificadosMediaStore: Map<String, Long>? = null
    ): ResultadoOrfas {
        val naLixeira = caminhosNaLixeira(context)
        var checados = 0
        var removidos = 0
        var bytesRemovidos = 0L
        val removidosCaminhos = ArrayList<String>()
        val raizStr = raiz(context).absolutePath.trimEnd('/')
        val volumes = HashMap<String, Boolean>()
        val pilha = ArrayDeque<File>()
        pilha.addLast(raiz(context))

        while (pilha.isNotEmpty() && checados < limite) {
            val pasta = pilha.removeLast()
            val filhos = try { pasta.listFiles() } catch (_: Exception) { null } ?: continue
            for (f in filhos) {
                if (checados >= limite) break
                // Arquivos de cache têm nome canonico com @mtime; para eles nao e necessario
                // chamar isDirectory, que fazia milhares de consultas de metadados no disco.
                if (!REGEX_ARQUIVO_CACHE.matches(f.name) && f.isDirectory) {
                    pilha.addLast(f)
                    continue
                }
                if (f.name.endsWith(".tmp")) {
                    // So' o que esta parado ha' muito tempo: um .tmp novo pode ser uma gravacao em
                    // andamento da fila. Apagar na hora fazia a miniatura falhar e gastar tentativa.
                    if (System.currentTimeMillis() - f.lastModified() > 600_000L) f.delete()
                    continue
                }
                // Fundos da geracao anterior (".fundo.webp") nao sao mais servidos:
                // o sufixo mudou para ".fundo2". Apagar em vez de deixar ocupando espaco.
                if (REGEX_FUNDO.containsMatchIn(f.name) && !f.name.endsWith(SUFIXO_FUNDO + ".webp")) {
                    val bytes = f.length()
                    if (f.delete()) {
                        removidos++
                        bytesRemovidos += bytes
                    }
                    continue
                }
                if (!f.name.endsWith(".webp")) continue

                checados++
                // O fundo fica ao lado da miniatura com o sufixo ".fundo":
                //   a.jpg@1730.webp   e   a.jpg@1730.fundo.webp
                // Sem tirar o sufixo antes de procurar o "@", o nome nao seria reconhecido
                // como pertencente a uma midia e o fundo seria apagado como orfao.
                val semExtensao = f.name.removeSuffix(".webp").removeSuffix(SUFIXO_FUNDO)
                val corte = semExtensao.lastIndexOf('@')
                if (corte <= 0) {
                    val bytes = f.length()
                    if (f.delete()) {
                        removidos++
                        bytesRemovidos += bytes
                    }
                    continue
                }
                val base = semExtensao.substring(0, corte)
                val mtime = semExtensao.substring(corte + 1).toLongOrNull() ?: -1L
                val relativo = f.parentFile.absolutePath.removePrefix(raizStr).trimStart('/')
                val caminhoOriginal = "/" + (if (relativo.isEmpty()) "" else relativo + "/") + base
                val original = File(caminhoOriginal)

                val existeNoMediaStore = modificadosMediaStore?.containsKey(caminhoOriginal) == true
                val existeNoDisco = if (existeNoMediaStore) true else original.isFile

                // Volume fora do ar (SD ejetado, OTG removido): nao e' midia que sumiu.
                if (!existeNoDisco && !volumeAcessivel(caminhoOriginal, volumes)) continue

                val sumiuDeVez = !existeNoDisco && !naLixeira.contains(caminhoOriginal)
                val dataMediaStore = modificadosMediaStore?.get(caminhoOriginal) ?: 0L
                val mudou = if (mtime <= 0L || !existeNoDisco) {
                    false
                } else if (existeNoMediaStore && dataMediaStore > 0L) {
                    kotlin.math.abs(dataMediaStore - mtime / 1000L) > 1L
                } else if (!existeNoMediaStore) {
                    original.lastModified() != mtime
                } else {
                    false
                }
                if (sumiuDeVez || mudou) {
                    val bytes = f.length()
                    if (f.delete()) {
                        removidosCaminhos.add(caminhoOriginal)
                        removidos++
                        bytesRemovidos += bytes
                    }
                }
            }
        }
        // A fila nao guarda mais nada desse caminho: se um arquivo novo aparecer no
        // mesmo lugar (apagar e copiar de volta), ele precisa ser enfileirado de novo.
        if (removidosCaminhos.isNotEmpty()) {
            try {
                FilaMiniaturas.esquecerCaminhos(removidosCaminhos)
            } catch (_: Exception) {
            }
        }
        return ResultadoOrfas(removidos, checados, bytesRemovidos)
    }

    /**
     * Nomes ORIGINAIS das midias que estao na lixeira. Desde o 8.4.0 a lixeira guarda o
     * arquivo PLANO, com nome proprio, e o caminho de origem fica no indice: comparar
     * File.name aqui dava falso negativo, e a miniatura de um item que estava na
     * lixeira era apagada como orfa - restaurar voltava a gerar tudo do zero.
     */
    /**
     * Caminhos ORIGINAIS das midias que ainda existem na lixeira.
     * Caminhos completos evitam que um arquivo de mesmo nome em outra pasta
     * proteja por engano o cache de uma midia apagada.
     */
    private fun caminhosNaLixeira(context: Context): HashSet<String> {
        val caminhos = HashSet<String>()
        val raizes = LinkedHashSet<File>()

        try { raizes.addAll(TrashStore.rootsFor(context)) } catch (_: Exception) {}
        try { raizes.add(File(TrashStore.legacyRoot(context), "storage")) } catch (_: Exception) {}

        // Inclui lixeiras publicas de volumes/cartoes atualmente montados.
        try {
            File("/storage").listFiles()?.forEach { volume ->
                if (volume.isDirectory) {
                    val raizVolume = File(volume, TrashStore.PUBLIC_DIR_NAME)
                    if (raizVolume.isDirectory) raizes.add(raizVolume)
                }
            }
        } catch (_: Exception) {
        }

        for (raiz in raizes) {
            if (!raiz.isDirectory) continue
            val indice = try {
                TrashStore.readFlatIndexFor(context, raiz)
            } catch (_: Exception) {
                HashMap<String, String>()
            }

            try {
                raiz.walkTopDown().forEach arquivo@{ arquivo ->
                    if (!arquivo.isFile) return@arquivo
                    if (arquivo.name == ".nomedia" || arquivo.name.endsWith(".tmp")) return@arquivo

                    // Na lixeira plana, o indice guarda o caminho de origem.
                    val doIndice =
                        if (arquivo.parentFile?.absolutePath == raiz.absolutePath) indice[arquivo.name]
                        else null

                    val chave = doIndice?.let { "recycle_bin$it" }
                        ?: try { TrashStore.toTrashKey(context, arquivo.absolutePath) }
                        catch (_: Exception) { "" }

                    if (!chave.startsWith("recycle_bin")) return@arquivo

                    val relativo = chave.removePrefix("recycle_bin")
                    val original = if (relativo.startsWith("/")) relativo
                        else "/" + relativo.trimStart('/')

                    if (original.length > 1) caminhos.add(original)
                }
            } catch (_: Exception) {
            }
        }

        return caminhos
    }

    /**
     * Apaga a miniatura permanente de UMA midia, qualquer que seja o mtime gravado no
     * nome. Pega tambem o fundo desfocado: os dois comecam com "nome@" na mesma pasta.
     * Usado quando a midia saiu de vez (lixeira esvaziada) - nao quando foi para a
     * lixeira, porque ali o restaurar precisa da miniatura pronta.
     */
    fun esquecer(context: Context, mediaPath: String): Boolean =
        esquecerEm(context, mediaPath, null) > 0

    fun esquecerVarios(context: Context, caminhos: Collection<String>): Int {
        if (caminhos.isEmpty()) return 0
        val cache = HashMap<String, Array<File>?>()
        var apagados = 0
        for (c in caminhos) {
            if (c.isEmpty()) continue
            apagados += esquecerEm(context, c, cache)
        }
        return apagados
    }

    private fun esquecerEm(context: Context, mediaPath: String, cache: HashMap<String, Array<File>?>?): Int {
        if (mediaPath.startsWith("content://")) return 0
        val relativo = mediaPath.trimStart('/')
        val nome = relativo.substringAfterLast('/')
        if (nome.isEmpty()) return 0
        val pasta = relativo.substringBeforeLast('/', "")
        val dir = if (pasta.isEmpty()) {
            raiz(context)
        } else {
            File(raiz(context), pasta)
        }
        val filhos = if (cache != null) {
            cache.getOrPut(dir.absolutePath) {
                try {
                    dir.listFiles()
                } catch (_: Exception) {
                    null
                }
            }
        } else {
            try {
                dir.listFiles()
            } catch (_: Exception) {
                null
            }
        } ?: return 0

        var apagados = 0
        val prefixo = nome + "@"
        for (f in filhos) {
            if (!f.name.startsWith(prefixo)) continue
            try {
                if (f.isFile && f.delete()) apagados++
            } catch (_: Exception) {
            }
        }
        val dirFundos = if (pasta.isEmpty()) fundosRaiz(context) else File(fundosRaiz(context), pasta)
        try {
            dirFundos.listFiles()?.forEach { f ->
                if (f.name.startsWith(prefixo) && f.isFile && f.delete()) apagados++
            }
        } catch (_: Exception) {
        }
        return apagados
    }

    /**
     * limparOrfas em passadas, ate' nao sobrar nada. Cada passada checa no maximo
     * `limitePorPassada` arquivos; quando uma passada checa menos que isso, a arvore
     * inteira ja' foi percorrida e para.
     */
    // Tamanho e limpeza por tipo (botoes em Configuracoes). Fundos sao os arquivos .fundo8.webp.
    private fun listarPorTipo(context: Context, fundo: Boolean): List<File> {
        val achados = ArrayList<File>()
        val pilha = ArrayDeque<File>()
        pilha.addLast(if (fundo) fundosRaiz(context) else raiz(context))
        while (pilha.isNotEmpty()) {
            val pasta = pilha.removeLast()
            for (f in pasta.listFiles() ?: continue) {
                if (f.isDirectory) {
                    pilha.addLast(f)
                } else if (f.name.endsWith(".webp") && REGEX_FUNDO.containsMatchIn(f.name) == fundo) {
                    achados.add(f)
                }
            }
        }
        return achados
    }

    fun tamanhoMiniaturasBytes(context: Context): Long = listarPorTipo(context, false).sumOf { it.length() }

    fun tamanhoFundosBytes(context: Context): Long = listarPorTipo(context, true).sumOf { it.length() }

    fun limparMiniaturas(context: Context) {
        listarPorTipo(context, false).forEach { it.delete() }
    }

    fun limparFundos(context: Context) {
        listarPorTipo(context, true).forEach { it.delete() }
    }

    // Fundos de midias que nao existem mais; e fundos antigos que ficaram na pasta da grade.
    private fun limparFundosOrfaos(
        context: Context,
        modificadosMediaStore: Map<String, Long>
    ): Pair<Int, Long> {
        val naLixeira = caminhosNaLixeira(context)
        val raizFundos = fundosRaiz(context)
        val volumes = HashMap<String, Boolean>()
        var fundosRemovidos = 0
        var bytesRemovidos = 0L

        fun apagar(f: File) {
            val bytes = f.length()
            if (f.delete()) {
                fundosRemovidos++
                bytesRemovidos += bytes
            }
        }
        val pilha = ArrayDeque<File>()
        pilha.addLast(raizFundos)
        while (pilha.isNotEmpty()) {
            val pasta = pilha.removeLast()
            for (f in pasta.listFiles() ?: continue) {
                if (!REGEX_ARQUIVO_CACHE.matches(f.name) && f.isDirectory) {
                    pilha.addLast(f)
                    continue
                }
                if (!f.name.endsWith(SUFIXO_FUNDO + ".webp")) {
                    // Geracao antiga (".fundo10.webp"...): nunca mais e' servida, so' ocupa espaco.
                    if (REGEX_FUNDO.containsMatchIn(f.name)) apagar(f)
                    continue
                }
                val semExt = f.name.removeSuffix(".webp").removeSuffix(SUFIXO_FUNDO)
                val corte = semExt.lastIndexOf('@')
                if (corte <= 0) continue
                val relPasta = pasta.absolutePath.removePrefix(raizFundos.absolutePath).trim('/')
                val midia = "/" + (if (relPasta.isEmpty()) "" else relPasta + "/") + semExt.substring(0, corte)
                val mtime = semExt.substringAfterLast('@').toLongOrNull() ?: -1L
                val existeNoMediaStore = modificadosMediaStore.containsKey(midia)
                val original = File(midia)
                val existeNoDisco = if (existeNoMediaStore) true else original.isFile

                val sumiuDeVez =
                    !existeNoDisco &&
                        !naLixeira.contains(midia) &&
                        volumeAcessivel(midia, volumes)

                val dataMediaStore = modificadosMediaStore[midia] ?: 0L
                val mudou = if (mtime <= 0L || !existeNoDisco) {
                    false
                } else if (existeNoMediaStore && dataMediaStore > 0L) {
                    kotlin.math.abs(dataMediaStore - mtime / 1000L) > 1L
                } else if (!existeNoMediaStore) {
                    original.lastModified() != mtime
                } else {
                    false
                }

                if (sumiuDeVez || mudou) apagar(f)
            }
        }
        val pilhaGrade = ArrayDeque<File>()
        pilhaGrade.addLast(raiz(context))
        while (pilhaGrade.isNotEmpty()) {
            val pasta = pilhaGrade.removeLast()
            for (f in pasta.listFiles() ?: continue) {
                if (f.isDirectory) pilhaGrade.addLast(f)
                else if (f.name.endsWith(SUFIXO_FUNDO + ".webp")) apagar(f)
            }
        }
        return Pair(fundosRemovidos, bytesRemovidos)
    }

    // Fundo do visualizador: a mesma requisicao (fonte, transformacao, tamanho) e' usada ao
    // exibir e ao pre-carregar as fotos vizinhas, para o cache do Glide reaproveitar.
    fun fundoFonteBlur(context: Context, path: String): Any = try {
        existente(context, path) ?: File(path)
    } catch (_: Exception) {
        File(path)
    }

    fun fundoAlturaBlur(context: Context): Int {
        val dm = context.resources.displayMetrics
        return (240f * dm.heightPixels / dm.widthPixels).toInt().coerceAtLeast(1)
    }

    fun preCarregarFundoBlur(context: Context, path: String) {
        com.bumptech.glide.Glide.with(context)
            .asBitmap()
            .load(fundoFonteBlur(context, path))
            .apply(com.bumptech.glide.request.RequestOptions.bitmapTransform(jp.wasabeef.glide.transformations.BlurTransformation(60, 3))
                .override(240, fundoAlturaBlur(context)))
            .preload()
    }

    // Opcoes do Glide para o fundo JA SALVO (exibir e pre-carregar usam esta mesma funcao).
    fun opcoesFundoSalvo(context: Context): com.bumptech.glide.request.RequestOptions {
        val dm = context.resources.displayMetrics
        return com.bumptech.glide.request.RequestOptions()
            .override((dm.widthPixels / 3).coerceAtLeast(1), (dm.heightPixels / 3).coerceAtLeast(1))
            .dontTransform()
    }

    // Fundo igual ao BestGallery: o Best desfoca a foto reduzida a 1/3 (cerca de 360 px) com raio 60.
    // Aqui a foto ja vem em 360 px e o desfoque usa BlurTransformation(60, 1): o mesmo efeito.
    // O resultado vai para o cache do Glide em disco, entao a proxima vez aparece na hora.
    fun fundoAlturaBest(context: Context): Int {
        val dm = context.resources.displayMetrics
        return (360f * dm.heightPixels / dm.widthPixels).toInt().coerceAtLeast(1)
    }

    fun fundoRequisicaoBest(context: Context, path: String): com.bumptech.glide.RequestBuilder<android.graphics.Bitmap> =
        com.bumptech.glide.Glide.with(context)
            .asBitmap()
            .load(if (path.startsWith("content://")) android.net.Uri.parse(path) else File(path))
            .thumbnail(0.2f)
            .apply(com.bumptech.glide.request.RequestOptions.bitmapTransform(jp.wasabeef.glide.transformations.BlurTransformation(60, 3)))

    fun preCarregarFundoBest(context: Context, path: String) {
        fundoRequisicaoBest(context, path).preload()
    }

    // Gera o fundo permanente com a MESMA requisicao do BestGallery: original decodado no
    // tamanho da tela, BlurTransformation(60,3). O bitmap salvo tem os mesmos pixels que o
    // Best mostra, mas abre instantaneo do disco (cache permanente).
    fun gerarFundoBest(context: Context, mediaPath: String): Boolean {
        if (mediaPath.startsWith("content://")) return false
        val mtime = mtimeDe(mediaPath)
        if (mtime <= 0L) return false
        val destino = arquivoFundo(context, mediaPath, mtime)
        if (destino.isFile && destino.length() > 0L) return true
        return try {
            val dm = context.resources.displayMetrics
            // Fonte = miniatura 320px (barata); alvo = tela/3 (mesmo tamanho de trabalho do
            // Best) com Blur(60,1). Decodificar o ORIGINAL em tela cheia aqui custava ~1s por
            // item e saturava a CPU, travando pasta/troca/varredura.
            val fonte = existente(context, mediaPath) ?: File(mediaPath)
            val target = com.bumptech.glide.Glide.with(context).asBitmap()
                .load(fonte)
                .apply(com.bumptech.glide.request.RequestOptions()
                    .override(dm.widthPixels / 3, dm.heightPixels / 3)
                    .transform(jp.wasabeef.glide.transformations.BlurTransformation(60, 1)))
                .submit()
            val bmp = target.get()
            val ok = bmp != null && gravarArquivo(destino, bmp, QUALIDADE_FUNDO)
            com.bumptech.glide.Glide.with(context).clear(target)
            if (ok) apagarFundosAntigos(destino)
            ok
        } catch (_: Exception) {
            false
        }
    }

    fun limparOrfasCompleto(context: Context, limitePorPassada: Int = Int.MAX_VALUE, maxPassadas: Int = 1): Int {
        val inicio = System.currentTimeMillis()
        val modificadosMediaStore = modificadosNoMediaStore(context)
        if (modificadosMediaStore == null) {
            com.goodwy.gallery.extensions.Right100Diag.add(
                "cache: limpeza cancelada; inventario MediaStore indisponivel"
            )
            return 0
        }

        var totalMiniaturas = 0
        var totalBytesMiniaturas = 0L
        var totalChecados = 0
        var passada = 0

        while (passada < maxPassadas) {
            val r = limparOrfasDetalhado(context, limitePorPassada, modificadosMediaStore)
            totalMiniaturas += r.removidos
            totalBytesMiniaturas += r.bytesRemovidos
            totalChecados += r.checados
            passada++
            if (r.checados < limitePorPassada) break
        }

        val fundos = limparFundosOrfaos(context, modificadosMediaStore)
        com.goodwy.gallery.extensions.Right100Diag.add(
            "cache: varredura concluida miniaturas=" + totalMiniaturas +
                " bytesMiniaturas=" + totalBytesMiniaturas +
                " fundos=" + fundos.first +
                " bytesFundos=" + fundos.second +
                " checados=" + totalChecados +
                " ms=" + (System.currentTimeMillis() - inicio)
        )
        return totalMiniaturas
    }

    /**
     * A miniatura acompanha a midia quando ela MUDA DE PASTA. O nome do arquivo de
     * miniatura e' o caminho da midia + mtime; mover muda o caminho, e sem isto a foto
     * chegava na pasta nova sem miniatura e era decodificada outra vez - exatamente o
     * que o usuario reclamou: "mover so' move, nao devia gerar de novo".
     *
     * mtime e' preservado pelo mover, entao basta RENOMEAR: nenhum byte e' decodificado.
     * Vale para a miniatura e para o fundo desfocado, que tem a mesma base.
     */
    fun mover(context: Context, origem: String, destino: String): Int =
        levarJunto(context, origem, destino, copiar = false)

    /** Copiar leva uma COPIA da miniatura: a midia nova ja' nasce pronta. */
    fun copiar(context: Context, origem: String, destino: String): Int =
        levarJunto(context, origem, destino, copiar = true)

    private fun pastaDe(context: Context, mediaPath: String): File {
        val relativo = mediaPath.trimStart('/')
        val pasta = relativo.substringBeforeLast('/', "")
        return if (pasta.isEmpty()) raiz(context) else File(raiz(context), pasta)
    }

    private fun levarJunto(context: Context, origem: String, destino: String, copiar: Boolean): Int {
        if (origem.startsWith("content://") || destino.startsWith("content://")) return 0
        val nomeOrigem = origem.trimStart('/').substringAfterLast('/')
        val nomeDestino = destino.trimStart('/').substringAfterLast('/')
        if (nomeOrigem.isEmpty() || nomeDestino.isEmpty()) return 0
        if (nomeOrigem == nomeDestino && pastaDe(context, origem) == pastaDe(context, destino)) return 0

        val dirOrigem = pastaDe(context, origem)
        val dirDestino = pastaDe(context, destino)
        val filhos = try {
            dirOrigem.listFiles()
        } catch (_: Exception) {
            null
        } ?: return 0

        var feitos = 0
        val prefixo = nomeOrigem + "@"
        try {
            dirDestino.mkdirs()
        } catch (_: Exception) {
        }
        for (f in filhos) {
            // Pega a miniatura, o fundo desfocado e o .tmp da mesma midia.
            if (!f.name.startsWith(prefixo)) continue
            val resto = f.name.substring(prefixo.length)
            val tail = resto.dropWhile { it.isDigit() }
            val mtimeAtual = mtimeDe(destino)
            val novoSufixo = if (mtimeAtual > 0L && tail.isNotEmpty()) mtimeAtual.toString() + tail else resto
            val novo = File(dirDestino, nomeDestino + "@" + novoSufixo)
            try {
                if (novo.exists()) continue
                if (copiar) {
                    f.copyTo(novo, false)
                    if (novo.length() > 0L) feitos++
                } else if (f.renameTo(novo)) {
                    feitos++
                } else if (f.copyTo(novo, false).length() > 0L && f.delete()) {
                    feitos++
                }
            } catch (_: Exception) {
            }
        }
        val po=origem.trimStart('/').substringBeforeLast('/', ""); val pd=destino.trimStart('/').substringBeforeLast('/', "")
        val oF=if(po.isEmpty()) fundosRaiz(context) else File(fundosRaiz(context),po)
        val dF=if(pd.isEmpty()) fundosRaiz(context) else File(fundosRaiz(context),pd)
        try {
            dF.mkdirs()
            oF.listFiles()?.forEach { f ->
                if (!f.name.startsWith(prefixo)) return@forEach
                val resto=f.name.substring(prefixo.length); val tail=resto.dropWhile { it.isDigit() }
                val mt=mtimeDe(destino); val ns=if(mt>0L && tail.isNotEmpty()) mt.toString()+tail else resto
                val novo=File(dF,nomeDestino+"@"+ns)
                if (novo.exists()) return@forEach
                if (copiar) { f.copyTo(novo,false); if(novo.length()>0L) feitos++ }
                else if (f.renameTo(novo)) feitos++
                else if (f.copyTo(novo,false).length()>0L && f.delete()) feitos++
            }
        } catch (_: Exception) {}
        return feitos
    }

    fun tamanhoBytes(context: Context): Long = tamanhoRaiz(context) + tamanhoFundosBytes(context)

    private fun tamanhoRaiz(context: Context): Long {
        var total = 0L
        val pilha = ArrayDeque<File>()
        pilha.addLast(raiz(context))
        while (pilha.isNotEmpty()) {
            val pasta = pilha.removeLast()
            val filhos = try { pasta.listFiles() } catch (_: Exception) { null } ?: continue
            for (f in filhos) {
                if (f.isDirectory) pilha.addLast(f) else total += f.length()
            }
        }
        return total
    }

    fun limparTudo(context: Context) {
        try { raiz(context).deleteRecursively() } catch (_: Exception) {}
        try { fundosRaiz(context).deleteRecursively() } catch (_: Exception) {}
    }
}
