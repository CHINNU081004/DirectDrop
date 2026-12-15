#pragma once

#include "Protocol.hpp"

#include <QAbstractSocket>
#include <QCryptographicHash>
#include <QDirIterator>
#include <QElapsedTimer>
#include <QFile>
#include <QFileInfo>
#include <QJsonArray>
#include <QJsonObject>
#include <QSslConfiguration>
#include <QSslSocket>
#include <QtEndian>

namespace directdrop {

struct SendMetrics {
    uint64_t bytesSent = 0;
    uint64_t totalBytes = 0;
    double currentMbps = 0.0;
    double averageMbps = 0.0;
    qint64 elapsedMs = 0;
    int verifiedFiles = 0;
    int totalFiles = 0;
};

class TlsSenderClient : public QObject {
    Q_OBJECT
public:
    explicit TlsSenderClient(QObject* parent = nullptr) : QObject(parent) {}

    void setChunkSize(int bytes) {
        m_chunkSize = qBound(64 * 1024, bytes, 4 * 1024 * 1024);
    }
    int chunkSize() const { return m_chunkSize; }
    SendMetrics lastMetrics() const { return m_lastMetrics; }

    bool sendFiles(const QString& host, quint16 port, const QStringList& localPaths, const QString& baseDir, QString* outError = nullptr) {
        QSslSocket sock;
        sock.setSocketOption(QAbstractSocket::LowDelayOption, 1);
        sock.setSocketOption(QAbstractSocket::SendBufferSizeSocketOption, 2 * 1024 * 1024);
        QSslConfiguration cfg = sock.sslConfiguration();
        cfg.setProtocol(QSsl::TlsV1_3OrLater);
        cfg.setPeerVerifyMode(QSslSocket::VerifyNone);
        sock.setSslConfiguration(cfg);

        sock.connectToHostEncrypted(host, port);
        if (!sock.waitForEncrypted(10000)) {
            if (outError) *outError = QStringLiteral("TLS connect failed: %1").arg(sock.errorString());
            return false;
        }

        sock.write(encodeJsonFrame(MessageType::Hello, {
            {QStringLiteral("deviceId"), QStringLiteral("linux-desktop")},
            {QStringLiteral("deviceName"), QSysInfo::machineHostName()}
        }));
        sock.write(encodeJsonFrame(MessageType::PairRequest, {{QStringLiteral("nonce"), QStringLiteral("desktop-send")}}));

        QJsonArray manifestFiles;
        QList<QPair<QString, QString>> items;
        uint64_t grandTotalBytes = 0;
        for (const QString& p : localPaths) {
            QFileInfo fi(p);
            if (!fi.exists() || !fi.isFile()) continue;
            QString rel = baseDir.isEmpty() ? fi.fileName() : QDir(baseDir).relativeFilePath(p);
            items.append({p, rel});
            grandTotalBytes += static_cast<uint64_t>(fi.size());
            manifestFiles.append(QJsonObject{{QStringLiteral("relativePath"), rel}, {QStringLiteral("size"), fi.size()}});
        }

        sock.write(encodeJsonFrame(MessageType::Manifest, {
            {QStringLiteral("jobId"), QStringLiteral("desktop-%1").arg(QDateTime::currentMSecsSinceEpoch())},
            {QStringLiteral("files"), manifestFiles}
        }));
        sock.flush();

        QElapsedTimer jobTimer;
        jobTimer.start();
        QElapsedTimer uiThrottle;
        uiThrottle.start();

        SendMetrics metrics;
        metrics.totalBytes = grandTotalBytes;
        metrics.totalFiles = items.size();

        // Pre-allocate reusable chunk buffer (zero per-chunk heap allocation)
        QByteArray chunkBuf;
        chunkBuf.resize(m_chunkSize);
        QByteArray framePayload;
        framePayload.resize(8 + m_chunkSize);

        for (int fileIdx = 0; fileIdx < items.size(); ++fileIdx) {
            const auto& pair = items[fileIdx];
            QFile f(pair.first);
            if (!f.open(QIODevice::ReadOnly)) continue;

            QCryptographicHash hash(QCryptographicHash::Sha256);
            while (!f.atEnd()) {
                qint64 n = f.read(chunkBuf.data(), m_chunkSize);
                if (n <= 0) break;
                hash.addData(QByteArrayView(chunkBuf.constData(), n));
            }
            QString sha = QString::fromLatin1(hash.result().toHex());
            f.seek(0);

            sock.write(encodeJsonFrame(MessageType::FileStart, {
                {QStringLiteral("relativePath"), pair.second},
                {QStringLiteral("size"), f.size()},
                {QStringLiteral("sha256"), sha}
            }));

            uint64_t offset = 0;
            while (!f.atEnd()) {
                qint64 n = f.read(chunkBuf.data(), m_chunkSize);
                if (n <= 0) break;
                framePayload.resize(8 + static_cast<int>(n));
                qToBigEndian<uint64_t>(offset, reinterpret_cast<uchar*>(framePayload.data()));
                std::memcpy(framePayload.data() + 8, chunkBuf.constData(), static_cast<size_t>(n));
                sock.write(encodeFrame(MessageType::FileChunk, framePayload));
                offset += static_cast<uint64_t>(n);
                metrics.bytesSent += static_cast<uint64_t>(n);

                // Backpressure guard so socket queue stays bounded for 30+ GB files
                if (sock.bytesToWrite() > 8 * 1024 * 1024) {
                    if (!sock.waitForBytesWritten(15000)) {
                        if (outError) *outError = QStringLiteral("Socket write stalled: %1").arg(sock.errorString());
                        return false;
                    }
                }
                if (uiThrottle.elapsed() >= 150) {
                    double sec = qMax(0.05, jobTimer.elapsed() / 1000.0);
                    metrics.averageMbps = (metrics.bytesSent / (1024.0 * 1024.0)) / sec;
                    metrics.currentMbps = metrics.averageMbps;
                    metrics.elapsedMs = jobTimer.elapsed();
                    emit sendMetricsUpdated(metrics, pair.second);
                    emit sendProgress(fileIdx + 1, items.size(), pair.second);
                    uiThrottle.restart();
                }
            }
            sock.write(encodeJsonFrame(MessageType::FileEnd, {}));
            metrics.verifiedFiles++;
            emit sendProgress(fileIdx + 1, items.size(), pair.second);
        }

        sock.write(encodeJsonFrame(MessageType::JobComplete, {}));
        sock.flush();
        while (sock.bytesToWrite() > 0) {
            if (!sock.waitForBytesWritten(15000)) break;
        }
        double totalSec = qMax(0.001, jobTimer.elapsed() / 1000.0);
        metrics.elapsedMs = jobTimer.elapsed();
        metrics.averageMbps = (metrics.bytesSent / (1024.0 * 1024.0)) / totalSec;
        metrics.currentMbps = metrics.averageMbps;
        m_lastMetrics = metrics;
        emit sendMetricsUpdated(metrics, QStringLiteral("Completed"));

        sock.disconnectFromHost();
        if (sock.state() != QAbstractSocket::UnconnectedState) {
            sock.waitForDisconnected(3000);
        }
        return true;
    }

signals:
    void sendProgress(int current, int total, const QString& fileName);
    void sendMetricsUpdated(const SendMetrics& metrics, const QString& currentFile);

private:
    int m_chunkSize = kDefaultChunkSize;
    SendMetrics m_lastMetrics;
};

} // namespace directdrop
