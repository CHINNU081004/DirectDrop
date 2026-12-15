#pragma once

#include "AdaptiveWifiPolicy.hpp"

#include <QGroupBox>
#include <QHBoxLayout>
#include <QLabel>
#include <QPushButton>
#include <QScrollArea>
#include <QVBoxLayout>
#include <QWidget>

namespace directdrop {

class LearnMorePage : public QWidget {
    Q_OBJECT
public:
    explicit LearnMorePage(QWidget* parent = nullptr) : QWidget(parent) {
        setObjectName(QStringLiteral("pageLearnMore"));
        auto* root = new QVBoxLayout(this);
        root->setContentsMargins(20, 20, 20, 20);
        root->setSpacing(12);

        auto* header = new QHBoxLayout();
        auto* btnBack = new QPushButton(QStringLiteral("← Back to Connect Device"), this);
        btnBack->setSizePolicy(QSizePolicy::Minimum, QSizePolicy::Fixed);
        auto* title = new QLabel(QStringLiteral("Understanding Wi-Fi Bands & Transports"), this);
        title->setStyleSheet(QStringLiteral("font-size: 18px; font-weight: 700; color: #FFFFFF;"));
        header->addWidget(btnBack);
        header->addWidget(title, 1);
        root->addLayout(header);

        connect(btnBack, &QPushButton::clicked, this, &LearnMorePage::backRequested);

        auto* scroll = new QScrollArea(this);
        scroll->setWidgetResizable(true);
        auto* body = new QWidget(scroll);
        body->setObjectName(QStringLiteral("pageOverview"));
        auto* bodyLayout = new QVBoxLayout(body);
        bodyLayout->setSpacing(12);

        auto addSection = [&](const QString& heading, QLabel** targetLabel, const QString& initialText) {
            auto* box = new QGroupBox(heading, body);
            auto* bl = new QVBoxLayout(box);
            auto* lbl = new QLabel(initialText, box);
            lbl->setWordWrap(true);
            lbl->setStyleSheet(QStringLiteral("color: rgba(241,245,249,0.92); font-size: 13px; line-height: 1.45;"));
            bl->addWidget(lbl);
            bodyLayout->addWidget(box);
            if (targetLabel) *targetLabel = lbl;
        };

        addSection(
            QStringLiteral("1. Understanding 2.4 GHz and 5 GHz"),
            nullptr,
            QStringLiteral(
                "• 2.4 GHz: Better range and wall penetration, often with more interference; practical for distant rooms.\n"
                "• 5 GHz: Higher potential throughput and channel capacity than congested 2.4 GHz, with shorter range through walls.\n"
                "Actual speed depends on hardware, signal strength, congestion, and storage speed."));

        addSection(
            QStringLiteral("2. Wi-Fi Direct vs LAN"),
            &m_secLayers,
            QString());

        addSection(
            QStringLiteral("3. What Is Missing on This Device?"),
            &m_secMissing,
            QString());

        bodyLayout->addStretch();
        scroll->setWidget(body);
        root->addWidget(scroll, 1);
    }

    void updateFromReport(const AdapterCapabilities& local, const TransferCompatibilityReport& report) {
        m_secLayers->setText(QStringLiteral(
            "Wi-Fi hardware support, Wi-Fi Direct availability, and LAN reachability are checked independently.\n"
            "Current status: Wi-Fi HW [2.4G=%1, 5G=%2] • Wi-Fi Direct=%3 • Active Link=%4")
            .arg(AdaptiveWifiPolicy::stateText(local.wifi.band24),
                 AdaptiveWifiPolicy::stateText(local.wifi.band5),
                 AdaptiveWifiPolicy::stateText(local.wifiDirect.available),
                 report.activeBandLabel));

        if (report.missingDiagnostics.isEmpty()) {
            m_secMissing->setText(QStringLiteral("No capability gaps detected (%1).").arg(report.recommendationHeadline));
        } else {
            m_secMissing->setText(QStringLiteral("• ") + report.missingDiagnostics.join(QStringLiteral("\n• ")));
        }
    }

signals:
    void backRequested();

private:
    QLabel* m_secLayers = nullptr;
    QLabel* m_secMissing = nullptr;
};

} // namespace directdrop
