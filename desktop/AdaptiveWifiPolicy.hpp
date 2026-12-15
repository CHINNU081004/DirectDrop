#pragma once

#include <QNetworkInterface>
#include <QProcess>
#include <QRegularExpression>
#include <QString>
#include <QStringList>
#include <QSysInfo>

namespace directdrop {

enum class BandMode {
    AutoRecommended = 0,
    Band24GHz = 1,
    Band5GHz = 2
};

enum class CapabilityState {
    Supported,
    Unsupported,
    PermissionRequired,
    Unknown
};

enum class TransportKind {
    WifiDirectP2p,
    Lan
};

enum class ReachabilityState {
    NotTested,
    Reachable,
    Unreachable,
    ClientIsolationSuspected
};

struct WifiBandCapabilities {
    CapabilityState band24 = CapabilityState::Unknown;
    CapabilityState band5 = CapabilityState::Unknown;
};

struct WifiDirectCapabilities {
    CapabilityState available = CapabilityState::Unknown;
    CapabilityState band24 = CapabilityState::Unknown;
    CapabilityState band5 = CapabilityState::Unknown;
    bool bandControlExposed = false;
};

struct LanCapabilities {
    CapabilityState available = CapabilityState::Unknown;
    int activeFrequencyMhz = 0;
    double linkRateMbps = 0.0;
    QString activeInterface;
    QStringList lanAddresses;
};

struct AdapterCapabilities {
    bool checked = false;
    bool iwAvailable = false;
    QString osName;
    QString cpuArch;
    WifiBandCapabilities wifi;
    WifiDirectCapabilities wifiDirect;
    LanCapabilities lan;
    QString summary;

    bool supports24GHz() const { return wifi.band24 == CapabilityState::Supported; }
    bool supports5GHz() const { return wifi.band5 == CapabilityState::Supported; }
    bool supportsP2p() const { return wifiDirect.available == CapabilityState::Supported; }
};

struct PeerCapabilities {
    QString name = QStringLiteral("Peer Device");
    bool known = false;
    WifiBandCapabilities wifi;
    CapabilityState wifiDirectAvailable = CapabilityState::Unknown;
    CapabilityState lanAvailable = CapabilityState::Unknown;
    int activeFrequencyMhz = 0;
};

struct ComparisonRow {
    QString label;
    QString localValue;
    QString peerValue;
};

struct TransportScore {
    TransportKind transport = TransportKind::Lan;
    int score = 0;
    bool available = false;
    bool isDirectRoute = false;
    bool requiresInternet = false;
    QString routeLabel;
    QString reason;
};

struct TransferCompatibilityReport {
    TransportKind recommendedTransport = TransportKind::Lan;
    BandMode recommendedBand = BandMode::AutoRecommended;
    QString recommendationHeadline;
    QString recommendationReason;
    QString activeBandLabel;
    QString expectedPerformance;
    QStringList missingDiagnostics;
    QList<ComparisonRow> rows;
};

class AdaptiveWifiPolicy {
public:
    static QString stateText(CapabilityState s) {
        switch (s) {
            case CapabilityState::Supported: return QStringLiteral("Supported");
            case CapabilityState::Unsupported: return QStringLiteral("Unsupported");
            case CapabilityState::PermissionRequired: return QStringLiteral("Permission required");
            case CapabilityState::Unknown: return QStringLiteral("Unknown");
        }
        return QStringLiteral("Unknown");
    }

    static QString bandLabel(BandMode m) {
        switch (m) {
            case BandMode::AutoRecommended: return QStringLiteral("Auto");
            case BandMode::Band24GHz: return QStringLiteral("2.4 GHz");
            case BandMode::Band5GHz: return QStringLiteral("5 GHz");
        }
        return QStringLiteral("Auto");
    }

    static QString activeBandFromMhz(int mhz) {
        if (mhz >= 2400 && mhz <= 2500) return QStringLiteral("2.4 GHz (%1 MHz)").arg(mhz);
        if (mhz >= 5150 && mhz <= 5900) return QStringLiteral("5 GHz (%1 MHz)").arg(mhz);
        return QStringLiteral("Unknown / not reported");
    }

    static AdapterCapabilities parseIwOutput(const QString& iwListOut, const QString& iwLinkOut = QString(), bool iwPresent = true) {
        AdapterCapabilities cap;
        cap.checked = true;
        cap.iwAvailable = iwPresent && !iwListOut.isEmpty();
        cap.osName = QSysInfo::prettyProductName();
        cap.cpuArch = QSysInfo::currentCpuArchitecture();

        if (cap.iwAvailable) {
            static const QRegularExpression freqRe(QStringLiteral(R"(\b(\d{4})(?:\.\d+)?\s*MHz\b)"));
            auto it = freqRe.globalMatch(iwListOut);
            bool seen24 = false, seen5 = false;
            while (it.hasNext()) {
                int mhz = it.next().captured(1).toInt();
                if (mhz >= 2400 && mhz <= 2500) seen24 = true;
                else if (mhz >= 5150 && mhz <= 5900) seen5 = true;
            }
            cap.wifi.band24 = seen24 ? CapabilityState::Supported : CapabilityState::Unsupported;
            cap.wifi.band5 = seen5 ? CapabilityState::Supported : CapabilityState::Unsupported;

            bool p2p = iwListOut.contains(QStringLiteral("P2P-client")) &&
                       iwListOut.contains(QStringLiteral("P2P-GO"));
            cap.wifiDirect.available = p2p ? CapabilityState::Supported : CapabilityState::Unsupported;
            cap.wifiDirect.band24 = p2p ? cap.wifi.band24 : CapabilityState::Unsupported;
            cap.wifiDirect.band5 = p2p ? cap.wifi.band5 : CapabilityState::Unsupported;
            cap.wifiDirect.bandControlExposed = false;
        } else {
            cap.wifi.band24 = CapabilityState::Unknown;
            cap.wifi.band5 = CapabilityState::Unknown;
            cap.wifiDirect.available = CapabilityState::Unknown;
        }

        static const QRegularExpression linkFreqRe(QStringLiteral(R"(freq:\s*(\d{4}))"));
        auto lm = linkFreqRe.match(iwLinkOut);
        if (lm.hasMatch()) cap.lan.activeFrequencyMhz = lm.captured(1).toInt();

        static const QRegularExpression rateRe(QStringLiteral(R"(tx bitrate:\s*([0-9]+(?:\.[0-9]+)?)\s*MBit/s)"));
        auto rm = rateRe.match(iwLinkOut);
        if (rm.hasMatch()) cap.lan.linkRateMbps = rm.captured(1).toDouble();

        cap.summary = QStringLiteral("Wi-Fi HW [2.4G=%1, 5G=%2] • P2P=%3 • Arch=%4")
            .arg(stateText(cap.wifi.band24), stateText(cap.wifi.band5),
                 stateText(cap.wifiDirect.available), cap.cpuArch);
        return cap;
    }

    static AdapterCapabilities probeCapabilities() {
        QProcess proc;
        proc.start(QStringLiteral("iw"), {QStringLiteral("list")});
        bool iwOk = proc.waitForFinished(2500) && proc.exitCode() == 0;
        QString iwOut = iwOk ? QString::fromUtf8(proc.readAllStandardOutput()) : QString();

        QString linkOut;
        QString activeIface;
        QStringList lanIps;
        for (const auto& iface : QNetworkInterface::allInterfaces()) {
            if (!(iface.flags() & QNetworkInterface::IsUp) ||
                (iface.flags() & QNetworkInterface::IsLoopBack)) {
                continue;
            }
            for (const auto& entry : iface.addressEntries()) {
                if (entry.ip().protocol() == QAbstractSocket::IPv4Protocol) {
                    lanIps.append(entry.ip().toString());
                    if (activeIface.isEmpty() && iface.name().startsWith(QStringLiteral("wl"))) {
                        activeIface = iface.name();
                    }
                }
            }
        }
        if (!activeIface.isEmpty() && iwOk) {
            QProcess linkProc;
            linkProc.start(QStringLiteral("iw"), {QStringLiteral("dev"), activeIface, QStringLiteral("link")});
            if (linkProc.waitForFinished(1500) && linkProc.exitCode() == 0) {
                linkOut = QString::fromUtf8(linkProc.readAllStandardOutput());
            }
        }

        AdapterCapabilities cap = parseIwOutput(iwOut, linkOut, iwOk);
        cap.lan.activeInterface = activeIface;
        cap.lan.lanAddresses = lanIps;
        cap.lan.available = lanIps.isEmpty() ? CapabilityState::Unsupported : CapabilityState::Supported;
        return cap;
    }

    static QString estimatePerformance(const AdapterCapabilities& local, TransportKind transport) {
        if (transport == TransportKind::Lan && local.lan.linkRateMbps > 0.0) {
            double lowMBs = qMax(1.0, (local.lan.linkRateMbps * 0.40) / 8.0);
            double highMBs = qMax(lowMBs, (local.lan.linkRateMbps * 0.65) / 8.0);
            return QStringLiteral("Link rate: %1 Mbps • Est. TCP: ~%2–%3 MB/s")
                .arg(local.lan.linkRateMbps, 0, 'f', 0)
                .arg(lowMBs, 0, 'f', 1)
                .arg(highMBs, 0, 'f', 1);
        }
        return QStringLiteral("Measured throughput shown once transfer starts.");
    }

    static TransferCompatibilityReport compareAndRecommend(
        const AdapterCapabilities& local,
        const PeerCapabilities& peer,
        TransportKind selectedTransport,
        BandMode requestedBand,
        ReachabilityState lanReachability
    ) {
        TransferCompatibilityReport r;
        r.activeBandLabel = local.lan.activeFrequencyMhz > 0
            ? activeBandFromMhz(local.lan.activeFrequencyMhz)
            : QStringLiteral("Unknown / not reported");
        r.expectedPerformance = estimatePerformance(local, selectedTransport);

        auto peerState = [&](CapabilityState s) { return peer.known ? stateText(s) : QStringLiteral("Unknown (not queried)"); };
        r.rows = {
            {QStringLiteral("2.4 GHz Wi-Fi HW/OS"), stateText(local.wifi.band24), peerState(peer.wifi.band24)},
            {QStringLiteral("5 GHz Wi-Fi HW/OS"), stateText(local.wifi.band5), peerState(peer.wifi.band5)},
            {QStringLiteral("Wi-Fi Direct"), stateText(local.wifiDirect.available), peerState(peer.wifiDirectAvailable)},
            {QStringLiteral("LAN Path"), stateText(local.lan.available),
             lanReachability == ReachabilityState::Reachable ? QStringLiteral("Reachable") :
             lanReachability == ReachabilityState::ClientIsolationSuspected ? QStringLiteral("Blocked / isolation suspected") :
             lanReachability == ReachabilityState::Unreachable ? QStringLiteral("Unreachable") : peerState(peer.lanAvailable)},
            {QStringLiteral("Active Network Freq"), r.activeBandLabel,
             peer.activeFrequencyMhz > 0 ? activeBandFromMhz(peer.activeFrequencyMhz) : QStringLiteral("Unknown")}
        };

        if (!local.iwAvailable) {
            r.missingDiagnostics << QStringLiteral("`iw` command unavailable or restricted; hardware band capabilities are Unknown.");
        }
        if (requestedBand == BandMode::Band5GHz && local.wifi.band5 == CapabilityState::Unsupported) {
            r.missingDiagnostics << QStringLiteral("5 GHz Wi-Fi was not reported by the local adapter.");
        }
        if (lanReachability == ReachabilityState::ClientIsolationSuspected || lanReachability == ReachabilityState::Unreachable) {
            r.missingDiagnostics << QStringLiteral("LAN peer is unreachable (check firewall, subnet, or AP client isolation).");
        } else if (local.lan.available == CapabilityState::Supported && lanReachability == ReachabilityState::NotTested) {
            r.missingDiagnostics << QStringLiteral("Both devices have LAN interfaces, but local reachability has not been verified yet.");
        }

        if (lanReachability == ReachabilityState::Reachable) {
            r.recommendedTransport = TransportKind::Lan;
            r.recommendedBand = requestedBand;
            r.recommendationHeadline = QStringLiteral("LAN Ready (TLS 1.3 + SAS)");
            r.recommendationReason = QStringLiteral("Local network path verified. Active OS link: %1.").arg(r.activeBandLabel);
        } else if (selectedTransport == TransportKind::WifiDirectP2p && local.wifiDirect.available == CapabilityState::Supported) {
            r.recommendedTransport = TransportKind::WifiDirectP2p;
            r.recommendedBand = requestedBand;
            r.recommendationHeadline = QStringLiteral("Wi-Fi Direct (%1)").arg(bandLabel(requestedBand));
            r.recommendationReason = QStringLiteral("Direct peer-to-peer link without requiring a shared local network.");
        } else if (local.lan.available == CapabilityState::Supported) {
            r.recommendedTransport = TransportKind::Lan;
            r.recommendedBand = requestedBand;
            r.recommendationHeadline = QStringLiteral("LAN (Local Network)");
            r.recommendationReason = QStringLiteral("Enter peer LAN IP and click Verify LAN to confirm reachability.");
        } else {
            r.recommendedTransport = TransportKind::Lan;
            r.recommendedBand = BandMode::AutoRecommended;
            r.recommendationHeadline = QStringLiteral("Auto — check network or permissions");
            r.recommendationReason = QStringLiteral("Neither Wi-Fi Direct nor an active LAN IP was confirmed.");
        }
        return r;
    }

    static QList<TransportScore> scoreTransports(
        const AdapterCapabilities& local,
        const PeerCapabilities& peer,
        ReachabilityState lanReachability,
        double recentLanMbps = 0.0,
        int p2pFailures = 0
    ) {
        QList<TransportScore> out;

        // 1. Direct Wi-Fi P2P
        TransportScore p2p;
        p2p.transport = TransportKind::WifiDirectP2p;
        p2p.isDirectRoute = true;
        p2p.routeLabel = QStringLiteral("Direct Wi-Fi (P2P)");
        p2p.available = (local.wifiDirect.available == CapabilityState::Supported) &&
                        (!peer.known || peer.wifiDirectAvailable != CapabilityState::Unsupported);
        if (p2p.available) {
            p2p.score = 80 + (local.wifi.band5 == CapabilityState::Supported ? 20 : 0) - qMin(50, p2pFailures * 25);
            p2p.reason = local.wifi.band5 == CapabilityState::Supported
                ? QStringLiteral("Direct peer-to-peer link (5 GHz capable, no router hop)")
                : QStringLiteral("Direct peer-to-peer link (2.4 GHz, no router hop)");
        } else {
            p2p.score = 0;
            p2p.reason = QStringLiteral("Wi-Fi Direct unsupported or unavailable");
        }
        out.append(p2p);

        // 2. Local Network (LAN)
        TransportScore lan;
        lan.transport = TransportKind::Lan;
        lan.isDirectRoute = false;
        lan.routeLabel = QStringLiteral("Local Network (LAN)");
        lan.available = (local.lan.available == CapabilityState::Supported) &&
                        (lanReachability != ReachabilityState::ClientIsolationSuspected);
        if (lan.available) {
            int base = (lanReachability == ReachabilityState::Reachable) ? 75 : 55;
            if (local.lan.linkRateMbps >= 400.0 || recentLanMbps >= 30.0) base += 20;
            else if (recentLanMbps > 0.0 && recentLanMbps < 5.0) base -= 15;
            lan.score = base;
            lan.reason = (lanReachability == ReachabilityState::Reachable)
                ? QStringLiteral("Verified local LAN route (link %1 Mbps)").arg(local.lan.linkRateMbps, 0, 'f', 0)
                : QStringLiteral("Local LAN interface available (reachability unverified)");
        } else {
            lan.score = 0;
            lan.reason = QStringLiteral("No usable local LAN path");
        }
        out.append(lan);

        std::sort(out.begin(), out.end(), [](const TransportScore& a, const TransportScore& b) {
            return a.score > b.score;
        });
        return out;
    }
};

} // namespace directdrop
