# RRC message schemas for the decoder

The app decodes the contents of LTE, NR, WCDMA (3G), PC5/V2X sidelink RRC, LPP, and ULP (SUPL) messages (Modem → Signalling) with the schemas
`app/src/main/assets/asn1/lte-rrc.schema`, `nr-rrc.schema`, `umts-rrc.schema`, `lpp.schema` and `ulp.schema`. A schema is the ASN.1 of the 3GPP/OMA
specifications, compiled and laid out as a compact list of nodes (gzip over JSON); the decoder itself
(`modem/asn1/Uper.kt`) knows nothing of the messages and reads only what the schema describes.

- `EUTRA-RRC-Definitions.asn`, `PC5-RRC-Definitions-LTE.asn`, `EUTRA-Sidelink-Preconf.asn` — TS 36.331 V19.3.0.
- `NR-RRC-Definitions.asn`, `PC5-RRC-Definitions-NR.asn`, `NR-Sidelink-Preconf.asn`, `NR-Sidelink-DiscoveryMessage.asn` — TS 38.331.
- `LPP-PDU-Definitions.asn` — TS 36.355 / TS 37.355 (LPP).
- `ULP.asn`, `ULP-Components.asn`, `SUPL.asn` — OMA-TS-ULP-V2_0 (SUPL user-plane location).
- `Class-definitions.asn`, `PDU-definitions.asn`, `InformationElements.asn`, `Constant-definitions.asn`,
  `Internode-definitions.asn` — of TS 25.331 (WCDMA RRC).
- `make_schema.py` compiles them with [asn1tools](https://github.com/eerimoq/asn1tools) (MIT; needed only here, it does
  not go into the app) and writes a schema in which identical subtrees are shared.

## Rebuilding (after the .asn files change)

```bash
python3 -m pip install --target /tmp/pyasn asn1tools
```

```bash
PYTHONPATH=/tmp/pyasn python3 make_schema.py ../../app/src/main/assets/asn1/lte-rrc.schema BCCH-BCH-Message,BCCH-DL-SCH-Message,BCCH-DL-SCH-Message-BR,PCCH-Message,DL-CCCH-Message,DL-DCCH-Message,UL-CCCH-Message,UL-DCCH-Message,MCCH-Message,SC-MCCH-Message-r13,UE-EUTRA-Capability,UECapabilityEnquiry,UE-EUTRA-Capability-v9a0-IEs,SBCCH-SL-BCH-Message,SBCCH-SL-BCH-Message-V2X-r14,MasterInformationBlock-SL,MasterInformationBlock-SL-V2X-r14,SL-Preconfiguration-r12,SL-V2X-Preconfiguration-r14 EUTRA-RRC-Definitions.asn PC5-RRC-Definitions-LTE.asn EUTRA-Sidelink-Preconf.asn
```

```bash
PYTHONPATH=/tmp/pyasn python3 make_schema.py ../../app/src/main/assets/asn1/nr-rrc.schema BCCH-BCH-Message,BCCH-DL-SCH-Message,DL-CCCH-Message,DL-DCCH-Message,PCCH-Message,UL-CCCH-Message,UL-CCCH1-Message,UL-DCCH-Message,RRCReconfiguration,RRCReconfigurationComplete,CellGroupConfig,RadioBearerConfig,MeasResultSCG-Failure,SIB2,SIB3,SIB4,SIB5,SIB6,SIB7,SIB8,SIB9,UE-NR-Capability,UE-MRDC-Capability,UE-CapabilityRequestFilterNR,UE-CapabilityRequestFilterCommon,UECapabilityEnquiry-v1560-IEs,FreqBandList,SBCCH-SL-BCH-Message,SCCH-Message,MasterInformationBlockSidelink,RRCReconfigurationSidelink,RRCReconfigurationCompleteSidelink,RRCReconfigurationFailureSidelink,UECapabilityEnquirySidelink,UECapabilityInformationSidelink,MeasurementReportSidelink,NotificationMessageSidelink-r17,RemoteUEInformationSidelink-r17,UuMessageTransferSidelink-r17,UEAssistanceInformationSidelink-r17,UEInformationRequestSidelink-r18,UEInformationResponseSidelink-r18,SL-PreconfigurationNR-r16,SL-MeasResultRelay-r17,SL-MeasResultListRelay-r17,BandCombinationListSidelinkNR-r16,SL-AccessInfo-L2U2N-r17 NR-RRC-Definitions.asn PC5-RRC-Definitions-NR.asn NR-Sidelink-Preconf.asn NR-Sidelink-DiscoveryMessage.asn
```

```bash
PYTHONPATH=/tmp/pyasn python3 make_schema.py ../../app/src/main/assets/asn1/lpp.schema LPP-Message,LocationCoordinates,Velocity,LocationError,LocationSource-r13,DisplacementTimeStamp-r15,Sensor-MeasurementInformation-r13,Sensor-MotionInformation-r15,Ellipsoid-Point,Ellipsoid-PointWithUncertaintyCircle,EllipsoidPointWithUncertaintyEllipse,EllipsoidPointWithAltitude,EllipsoidPointWithAltitudeAndUncertaintyEllipsoid,EllipsoidArc,Polygon,HorizontalVelocity,HorizontalWithVerticalVelocity,HorizontalWithVerticalVelocityAndUncertainty LPP-PDU-Definitions.asn
```

```bash
PYTHONPATH=/tmp/pyasn python3 make_schema.py ../../app/src/main/assets/asn1/ulp.schema ULP-PDU ULP.asn ULP-Components.asn SUPL.asn
```

```bash
PYTHONPATH=/tmp/pyasn python3 make_schema.py ../../app/src/main/assets/asn1/umts-rrc.schema UL-CCCH-Message,UL-DCCH-Message,DL-CCCH-Message,DL-DCCH-Message,BCCH-BCH-Message,BCCH-FACH-Message,PCCH-Message,MCCH-Message,MSCH-Message,MasterInformationBlock,SysInfoType1,SysInfoType10,SysInfoType11,SysInfoType11bis,SysInfoType11ter,SysInfoType12,SysInfoType13,SysInfoType13-1,SysInfoType13-2,SysInfoType13-3,SysInfoType13-4,SysInfoType14,SysInfoType15,SysInfoType15-1,SysInfoType15-1bis,SysInfoType15-1ter,SysInfoType15-2,SysInfoType15-2bis,SysInfoType15-2ter,SysInfoType15-3,SysInfoType15-3bis,SysInfoType15-4,SysInfoType15-5,SysInfoType15-6,SysInfoType15-7,SysInfoType15-8,SysInfoType15bis,SysInfoType16,SysInfoType17,SysInfoType18,SysInfoType19,SysInfoType2,SysInfoType20,SysInfoType21,SysInfoType22,SysInfoType23,SysInfoType24,SysInfoType25,SysInfoType3,SysInfoType4,SysInfoType5,SysInfoType5bis,SysInfoType6,SysInfoType7,SysInfoType8,SysInfoType9,SysInfoTypeSB1,SysInfoTypeSB2,SysInfoTypeSB3,System-Information-Container,InterRATHandoverInfo,UE-RadioAccessCapabilityInfo Class-definitions.asn PDU-definitions.asn InformationElements.asn Constant-definitions.asn Internode-definitions.asn
```

For 3G the roots are the channels' messages, every system information block and InterRATHandoverInfo (the 3G
capability that LTE and NR carry in a container of rat-Type utra): a Qualcomm modem logs SIBs already put together from
their segments on their own (`SysInfoType 3` and so on in `modem/qc/L3.kt`), while whole SIBs inside
`System Information-BCH` are decoded in place by their `sib-Type`. The 3G schema was checked against asn1tools on 400
random channel messages and SIBs (all matched, except the default values asn1tools fills in).

The second argument names the types decoding may start from: the channels' messages, what travels inside other messages
as a string of bytes, and the pieces a Qualcomm modem logs on their own (`RRCReconfiguration`,
`RRCReconfigurationComplete`, `MeasResultSCG-Failure`, `RadioBearerConfig`, `SIB2`…`SIB9` — see `modem/qc/L3.kt`;
`UE-EUTRA-Capability-v9a0-IEs` — the late parts of the LTE capability that travel in `lateNonCriticalExtension`, bands
above 64 among them). Schema files must not be named `.gz`: Android's packager unpacks and renames such files.

Octet strings that hold a type of their own by the standard (`OCTET STRING (CONTAINING T)`: the late extensions of LTE
SIB1/2/3/5/6, the NR and LTE capabilities' `lateNonCriticalExtension`, `receivedFilters`, `masterCellGroup`…) are marked
with that type in the schema (the fifth element of an `"OS"` node), and the type itself goes into `named`; the decoder
reads them in place and leaves hex when the bytes do not decode. asn1tools parses the `CONTAINING` constraint but does
not keep it, so `make_schema.py` takes it from the .asn text, by the name of the type the field is in and the field's
name. BIT STRING (CONTAINING …) is marked the same way — that is how 25.331 writes its extension containers. Fields
where LTE holds an NR type (which 36.331 cannot write so) are opened by name in `MessageDecoder.kt`. The anonymous
copy's trace (`RrcMask`) still sees such strings as one string.

The LPP roots besides the message are what RRC carries as plain octets, naming the type only in the field's description:
the place, speed and time of a fix in LTE's LocationInfo and NR's CommonLocationInfo, satellite reference locations,
sensor readings. `MessageDecoder.kt` maps the fields to the types; `gnss-TOD-msec`, an integer without a type of its
own, is read there.

The decoder was checked against asn1tools itself on a hundred messages captured from a phone: every field matched;
asn1tools also fills in default values that were not on the air, while the app shows only what was sent.
