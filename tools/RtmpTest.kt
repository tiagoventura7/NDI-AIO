import com.tiagoventura.ndiaio.RtmpClient
import com.tiagoventura.ndiaio.RtmpTarget

/** Liga aos serviços reais com uma chave inválida: serve para confirmar que o protocolo é aceite até à publicação. */
fun main(args: Array<String>) {
    for (a in args) {
        val c = RtmpClient(RtmpTarget.parse(a, "chave-invalida-de-teste")!!)
        val r = try { c.connect(10_000); "ACEITE" } catch (e: Exception) { "${e.javaClass.simpleName}: ${e.message}" }
        println("SERVICO $a -> etapa ${c.stage} | $r"); c.close()
    }
}
