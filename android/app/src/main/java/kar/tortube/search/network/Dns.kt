package kar.tortube.search.network

import kar.tortube.search.domain.model.DohProvider

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.runBlocking

import okhttp3.Dns
import okhttp3.OkHttpClient
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap

class DynamicDns(private val dohProvider: Flow<DohProvider>) : Dns {
    private val bootstrapClient by lazy { OkHttpClient.Builder().build() }
    private val cache = ConcurrentHashMap<DohProvider, Dns>()

    override fun lookup(hostname: String): List<InetAddress> {
        val provider = runBlocking { dohProvider.firstOrNull() } ?: DohProvider.Default
        val resolvedDns = cache.computeIfAbsent(provider) { createDns(it) }
        return resolvedDns.lookup(hostname)
    }

    private fun createDns(dohProvider: DohProvider): Dns = when (dohProvider) {
        DohProvider.Default -> Dns.SYSTEM
        DohProvider.Cloudflare -> DohProviders.buildCloudflare(bootstrapClient)
        DohProvider.NextDNS -> DohProviders.buildNextDNS(bootstrapClient)
        DohProvider.Google -> DohProviders.buildGoogle(bootstrapClient)
        DohProvider.AdGuard -> DohProviders.buildAdGuard(bootstrapClient)
        DohProvider.Quad9 -> DohProviders.buildQuad9(bootstrapClient)
        DohProvider.AliDNS -> DohProviders.buildAliDNS(bootstrapClient)
        DohProvider.DNSPod -> DohProviders.buildDNSPod(bootstrapClient)
        DohProvider.ThreeSixty -> DohProviders.build360(bootstrapClient)
        DohProvider.Quad101 -> DohProviders.buildQuad101(bootstrapClient)
        DohProvider.ControlD -> DohProviders.buildControlD(bootstrapClient)
        DohProvider.Njalla -> DohProviders.buildNajalla(bootstrapClient)
        DohProvider.Shecan -> DohProviders.buildShecan(bootstrapClient)
    }
}