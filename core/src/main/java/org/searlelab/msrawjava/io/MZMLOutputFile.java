package org.searlelab.msrawjava.io;

import static org.searlelab.msrawjava.io.mzml.MzmlConstants.*;

import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import org.searlelab.msrawjava.Version;
import org.searlelab.msrawjava.io.mzml.InstrumentId;
import org.searlelab.msrawjava.io.mzml.InstrumentModelCv;
import org.searlelab.msrawjava.io.mzml.MzmlBinaryUtils;
import org.searlelab.msrawjava.io.utils.StreamCopy;
import org.searlelab.msrawjava.logging.Logger;
import org.searlelab.msrawjava.model.AcquiredSpectrum;
import org.searlelab.msrawjava.model.FragmentScan;
import org.searlelab.msrawjava.model.PrecursorScan;
import org.searlelab.msrawjava.model.Range;
import org.searlelab.msrawjava.model.WindowData;

/**
 * MZMLOutputFile writes mzML in a streaming manner, assembling instrument/run metadata and spectra into a consistent,
 * indexed XML artifact. It emphasizes deterministic serialization and controlled memory use, mapping the project's
 * model types to mzML structures while keeping CV terms and checksums coherent.
 */
public class MZMLOutputFile implements OutputSpectrumFile {

	private static final String SPECTRUM_LIST_COUNT_PLACEHOLDER="SPECTRUM_LIST_COUNT_PLACEHOLDER";
	private static final String METADATA_USERPARAM_PREFIX="msrawjava.metadata.";

	private Path tempPath=null;
	private BufferedWriter out=null;
	private boolean headerWritten=false;
	private boolean spectrumListOpen=false;
	private long spectrumCount=0;
	private Map<String, String> meta=new HashMap<>();

	private String sourcePath=null;
	private String sourceName=null;
	private String brukerSourceChecksum;

	@Override
	public String getFileExtension() {
		return MZML_EXTENSION;
	}

	@Override
	public void setRanges(HashMap<Range, WindowData> ranges) {
		/* ignore */ }

	@Override
	public void addMetadata(Map<String, String> data) throws IOException, SQLException {
		if (data!=null) {
			meta.putAll(data);
		}
	}

	public void openFile() throws IOException {
		tempPath=Files.createTempFile("mzml_stream_", MZML_EXTENSION);
		out=Files.newBufferedWriter(tempPath, StandardCharsets.UTF_8);
	}

	@Override
	public void setFileName(String fileName, String fileLocation) throws IOException, SQLException {
		this.sourceName=(fileName!=null?fileName:meta.getOrDefault("filename", "source"));
		this.sourcePath=(fileLocation!=null?fileLocation:meta.getOrDefault("filelocation", null));

		writeMZMLHeader();
	}

	@Override
	public void saveAsFile(File userFile) throws IOException, SQLException {
		if (spectrumListOpen) {
			closeSpectrumListAndRun();
		}
		if (out!=null) {
			out.flush();
			out.close();
			out=null;
		}
		if (userFile.getParentFile()!=null) {
			Files.createDirectories(userFile.getParentFile().toPath());
		}

		// Replace placeholder with spectrumList count
		StreamCopy.streamReplace(tempPath, userFile.toPath(), SPECTRUM_LIST_COUNT_PLACEHOLDER, Long.toString(spectrumCount));
	}

	@Override
	public void addSpectra(ArrayList<PrecursorScan> precursors, ArrayList<FragmentScan> stripes) throws Exception {
		if (!headerWritten) writeMZMLHeader();
		if (!spectrumListOpen) openSpectrumList();

		ArrayList<AcquiredSpectrum> spectra=new ArrayList<AcquiredSpectrum>();
		spectra.addAll(precursors);
		spectra.addAll(stripes);
		spectra.sort(Comparator.comparingDouble(AcquiredSpectrum::getScanStartTime));
		for (AcquiredSpectrum spectrum : spectra) {
			if (spectrum instanceof PrecursorScan) {
				writeSpectrumMS1((PrecursorScan)spectrum);
			} else if (spectrum instanceof FragmentScan) {
				writeSpectrumMS2((FragmentScan)spectrum);
			}
		}
		out.flush();
	}

	@Override
	public void close() {
		try {
			if (spectrumListOpen) {
				closeSpectrumListAndRun();
			}
			if (out!=null) {
				out.flush();
				out.close();
			}
		} catch (Exception ignore) {
			Logger.errorException(ignore);
		} finally {
			out=null;
		}
	}

	private void writeMZMLHeader() throws IOException {
		if (headerWritten) return;

		// XML declaration + mzML root + CV list
		out.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
		out.write("<mzML xmlns=\"http://psi.hupo.org/ms/mzml\" xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\""
				+" xsi:schemaLocation=\"http://psi.hupo.org/ms/mzml http://psi.hupo.org/ms/mzml/schema/mzML1.1.1.xsd\""+" version=\"1.1.1\">\n");

		out.write("  <cvList count=\"2\">\n");
		out.write("    <cv id=\"MS\" fullName=\"Proteomics Standards Initiative Mass Spectrometry Ontology\" version=\""+InstrumentModelCv.CV_VERSION+"\" "
				+"URI=\"https://raw.githubusercontent.com/HUPO-PSI/psi-ms-CV/master/psi-ms.obo\"/>\n");
		out.write("    <cv id=\"UO\" fullName=\"Unit Ontology\" version=\"09:04:2014\" "
				+"URI=\"https://raw.githubusercontent.com/bio-ontology-research-group/unit-ontology/master/unit.obo\"/>\n");
		out.write("  </cvList>\n");

		writeFileDescription();
		boolean thermo=InstrumentModelCv.isThermoMetadata(meta);
		writeReferenceableParamGroupList(thermo);
		writeSoftwareList();
		writeInstrumentConfigurationList(thermo);
		writeDataProcessingList();

		out.write("  <run id=\"run1\" defaultInstrumentConfigurationRef=\"IC1\">\n");

		headerWritten=true;
	}

	void setBrukerSourceChecksum(String checksum) {
		brukerSourceChecksum=checksum;
	}

	private void writeFileDescription() throws IOException {
		out.write("  <fileDescription>\n");
		out.write("    <fileContent>\n");
		out.write("      <cvParam cvRef=\"MS\" accession=\""+CV_MS1_SPECTRUM+"\" name=\"MS1 spectrum\" value=\"\"/>\n");
		out.write("      <cvParam cvRef=\"MS\" accession=\""+CV_MSN_SPECTRUM+"\" name=\"MSn spectrum\" value=\"\"/>\n");
		out.write("    </fileContent>\n");

		out.write("    <sourceFileList count=\"1\">\n");
		String srcId="SRC1";
		String srcName=(sourceName!=null?sourceName:"source");
		boolean bruker=VendorFile.BRUKER.matchesName(srcName);
		if (bruker) srcName="analysis.tdf";
		String srcLoc=sourcePath==null?"file:///":escapeXml(bruker?Path.of(sourcePath).toUri().toASCIIString():"file://"+sourcePath);
		out.write("      <sourceFile id=\""+srcId+"\" name=\""+escapeXml(srcName)+"\" location=\""+srcLoc+"\">\n");
		out.write("        <cvParam cvRef=\"MS\" accession=\""+CV_SCAN_NUMBER_NATIVE_ID+"\" name=\"scan number only nativeID format\" value=\"\"/>\n");

		String formatAcc=guessFileFormatAccession(srcName, meta);
		String formatName=cvName(formatAcc);
		out.write("        <cvParam cvRef=\"MS\" accession=\""+formatAcc+"\" name=\""+formatName+"\" value=\"\"/>\n");

		String sha1=brukerSourceChecksum;
		if (sha1==null&&sourcePath!=null) {
			if (bruker&&Files.isDirectory(Path.of(sourcePath))) {
				Path tdf=Path.of(sourcePath, "analysis.tdf");
				if (!Files.isRegularFile(tdf)) tdf=Path.of(sourcePath, "Analysis.tdf");
				sha1=computeSHA1Safe(tdf.toString());
			} else if (!bruker) {
				sha1=computeSHA1Safe(sourcePath);
			}
		}

		if (sha1==null) sha1="0000000000000000000000000000000000000000"; // worst case placeholder
		out.write("        <cvParam cvRef=\"MS\" accession=\""+CV_SHA1+"\" name=\"SHA-1\" value=\""+sha1+"\"/>\n");
		writeRoundTripMetadataUserParams();

		out.write("      </sourceFile>\n");
		out.write("    </sourceFileList>\n");

		out.write("  </fileDescription>\n");
	}

	private void writeRoundTripMetadataUserParams() throws IOException {
		if (meta.isEmpty()) return;
		ArrayList<String> keys=new ArrayList<>(meta.keySet());
		Collections.sort(keys);
		for (String key : keys) {
			if (key==null||key.isBlank()) continue;
			String value=meta.get(key);
			if (value==null) continue;
			out.write("        <userParam name=\""+escapeXml(METADATA_USERPARAM_PREFIX+key)+"\" value=\""+escapeXml(value)+"\"/>\n");
		}
	}

	private void writeReferenceableParamGroupList(boolean thermo) throws IOException {
		out.write("  <referenceableParamGroupList count=\"1\">\n");
		out.write("    <referenceableParamGroup id=\"CommonInstrumentParams\">\n");

		// Instrument family / model
		String vendor=meta.getOrDefault("meta.InstrumentVendor", "");
		String modelName=InstrumentModelCv.modelName(meta).orElse("");
		Optional<InstrumentId> model=InstrumentModelCv.find(modelName);

		if (model.isPresent()) {
			InstrumentId term=model.get();
			out.write("      <cvParam cvRef=\"MS\" accession=\""+term.accession+"\" name=\""+escapeXml(term.name)+"\" value=\"\"/>\n");
		} else if (modelName.isEmpty()&&thermo) {
			out.write("      <cvParam cvRef=\"MS\" accession=\""+CV_THERMO_FISHER_INSTRUMENT_MODEL+"\" name=\"Thermo Fisher Scientific instrument model\" value=\"\"/>\n");
		} else if (modelName.isEmpty()&&vendor.toLowerCase(Locale.ROOT).contains("bruker")) {
			out.write("      <cvParam cvRef=\"MS\" accession=\""+CV_BRUKER_INSTRUMENT_MODEL+"\" name=\"Bruker Daltonics instrument model\" value=\"\"/>\n");
		} else {
			// Fallback: generic instrument model term
			out.write("      <cvParam cvRef=\"MS\" accession=\""+CV_INSTRUMENT_MODEL+"\" name=\"instrument model\" value=\""+escapeXml(modelName)+"\"/>\n");
		}

		// instrument serial number if present
		String serial=meta.getOrDefault("meta.InstrumentSerialNumber", meta.getOrDefault("instrument.serial_number", null));
		if (serial!=null&&!serial.isEmpty()) {
			out.write("      <cvParam cvRef=\"MS\" accession=\""+CV_INSTRUMENT_SERIAL_NUMBER+"\" name=\"instrument serial number\" value=\""+escapeXml(serial)+"\"/>\n");
		}

		out.write("    </referenceableParamGroup>\n");
		out.write("  </referenceableParamGroupList>\n");
	}

	private void writeSoftwareList() throws IOException {
		boolean hasAcq=meta.containsKey("meta.AcquisitionSoftware");
		out.write("  <softwareList count=\""+(hasAcq?"2":"1")+"\">\n");

		if (hasAcq) {
			String acq=meta.get("meta.AcquisitionSoftware");
			String acqVer=meta.getOrDefault("meta.AcquisitionSoftwareVersion", "unknown");
			out.write("    <software id=\"ACQ\" version=\""+escapeXml(acqVer)+"\">\n");
			out.write("      <cvParam cvRef=\"MS\" accession=\""+CV_ACQUISITION_SOFTWARE+"\" name=\"acquisition software\" value=\""+escapeXml(acq)+"\"/>\n");
			out.write("    </software>\n");
		}

		out.write("    <software id=\"msrawjava\" version=\""+escapeXml(Version.getVersion())+"\">\n");
		out.write("      <cvParam cvRef=\"MS\" accession=\""+CV_CUSTOM_SOFTWARE+"\" name=\"custom unreleased software tool\" value=\"msrawjava\"/>\n");
		out.write("    </software>\n");
		out.write("  </softwareList>\n");
	}

	private void writeInstrumentConfigurationList(boolean thermo) throws IOException {
		String modelName=InstrumentModelCv.modelName(meta).orElse("");
		Optional<InstrumentId> model=InstrumentModelCv.find(modelName);
		String modelLc=model.map(term -> term.name).orElse(modelName).toLowerCase(Locale.ROOT);
		boolean astral=model.filter(term -> CV_ORBITRAP_ASTRAL.equals(term.accession)||CV_ORBITRAP_ASTRAL_ZOOM.equals(term.accession)).isPresent();
		out.write("  <instrumentConfigurationList count=\"1\">\n");
		out.write("    <instrumentConfiguration id=\"IC1\">\n");
		out.write("      <referenceableParamGroupRef ref=\"CommonInstrumentParams\"/>\n");
		out.write("      <componentList count=\""+(astral?6:3)+"\">\n");

		// Source
		out.write("        <source order=\"1\">\n");
		out.write("          <cvParam cvRef=\"MS\" accession=\""+CV_ELECTROSPRAY_IONIZATION+"\" name=\"electrospray ionization\" value=\"\"/>\n");
		out.write("        </source>\n");

		if (astral) {
			// Multi-analyzer descriptions are intentionally limited to Astral; other hybrids retain the best-effort single-analyzer mapping.
			writeInstrumentComponent("analyzer", 2, CV_QUADRUPOLE, "quadrupole");
			writeInstrumentComponent("analyzer", 3, CV_ORBITRAP, "orbitrap");
			writeInstrumentComponent("analyzer", 4, CV_ASTRAL_ANALYZER, "asymmetric track lossless time-of-flight analyzer");
			writeInstrumentComponent("detector", 5, CV_INDUCTIVE_DETECTOR, "inductive detector");
			// Astral HDR photomultiplier: Thermo poster PO156-2024-EN, "Optimization of the Astral detection system".
			// https://documents.thermofisher.com/TFS-Assets/CMD/posters/po-156-astral-detection-ion-sensitivity-proteome-po156-asms2024-en.pdf
			writeInstrumentComponent("detector", 6, CV_PHOTOMULTIPLIER, "photomultiplier");
		} else {
			writeSingleAnalyzerComponents(thermo, modelLc);
		}

		out.write("      </componentList>\n");
		if (meta.containsKey("meta.AcquisitionSoftware")) {
			out.write("      <softwareRef ref=\"ACQ\"/>\n");
		}
		out.write("    </instrumentConfiguration>\n");
		out.write("  </instrumentConfigurationList>\n");
	}

	private void writeInstrumentComponent(String type, int order, String accession, String name) throws IOException {
		out.write("        <"+type+" order=\""+order+"\">\n");
		out.write("          <cvParam cvRef=\"MS\" accession=\""+accession+"\" name=\""+escapeXml(name)+"\" value=\"\"/>\n");
		out.write("        </"+type+">\n");
	}

	private void writeSingleAnalyzerComponents(boolean thermo, String modelLc) throws IOException {
		out.write("        <analyzer order=\"2\">\n");
		if (thermo) {
			if (modelLc.contains("stellar")) {
				out.write("          <cvParam cvRef=\"MS\" accession=\""+CV_LINEAR_ION_TRAP+"\" name=\"linear ion trap\" value=\"\"/>\n");
			} else if (modelLc.contains("orbitrap")||modelLc.contains("exactive")) {
				out.write("          <cvParam cvRef=\"MS\" accession=\""+CV_ORBITRAP+"\" name=\"orbitrap\" value=\"\"/>\n");
			} else {
				out.write("          <cvParam cvRef=\"MS\" accession=\""+CV_MASS_ANALYZER_TYPE+"\" name=\"mass analyzer type\" value=\"\"/>\n");
			}
		} else {
			out.write("          <cvParam cvRef=\"MS\" accession=\""+CV_TIME_OF_FLIGHT+"\" name=\"time-of-flight\" value=\"\"/>\n");
		}
		out.write("        </analyzer>\n");

		out.write("        <detector order=\"3\">\n");
		if (thermo&&modelLc.contains("stellar")) {
			// Stellar's photomultiplier: Thermo brochure BR002761, "Extended scale detector".
			// https://documents.thermofisher.com/TFS-Assets/CMD/brochures/br-002761-ms-stellar-mass-spectrometer-br002761-en.pdf
			out.write("          <cvParam cvRef=\"MS\" accession=\""+CV_PHOTOMULTIPLIER+"\" name=\"photomultiplier\" value=\"\"/>\n");
		} else if (modelLc.contains("orbitrap")||modelLc.contains("exactive")) {
			out.write("          <cvParam cvRef=\"MS\" accession=\""+CV_INDUCTIVE_DETECTOR+"\" name=\"inductive detector\" value=\"\"/>\n");
		} else if (thermo) {
			out.write("          <cvParam cvRef=\"MS\" accession=\""+CV_DETECTOR_TYPE+"\" name=\"detector type\" value=\"\"/>\n");
		} else {
			out.write("          <cvParam cvRef=\"MS\" accession=\""+CV_MICROCHANNEL_PLATE_DETECTOR+"\" name=\"microchannel plate detector\" value=\"\"/>\n");
		}
		out.write("        </detector>\n");
	}

	private void writeDataProcessingList() throws IOException {
		out.write("  <dataProcessingList count=\"1\">\n");
		out.write("    <dataProcessing id=\"msrawjava_processing\">\n");
		out.write("      <processingMethod order=\"0\" softwareRef=\"msrawjava\">\n");
		out.write("        <cvParam cvRef=\"MS\" accession=\""+CV_CONVERSION_TO_MZML+"\" name=\"Conversion to mzML\" value=\"\"/>\n");
		out.write("      </processingMethod>\n");
		out.write("    </dataProcessing>\n");
		out.write("  </dataProcessingList>\n");
	}

	private void openSpectrumList() throws IOException {
		// ★ Write a stable placeholder we'll replace at saveAsFile(...)
		out.write("    <spectrumList count=\""+SPECTRUM_LIST_COUNT_PLACEHOLDER+"\" defaultDataProcessingRef=\"msrawjava_processing\">\n");
		spectrumListOpen=true;
	}

	private void closeSpectrumListAndRun() throws IOException {
		out.write("    </spectrumList>\n");
		out.write("  </run>\n");
		out.write("</mzML>\n");
		spectrumListOpen=false;
	}

	private void writeSpectrumMS1(PrecursorScan scan) throws IOException {
		final int n=Math.min(scan.getMassArray().length, scan.getIntensityArray().length);
		String id="scan="+scan.getSpectrumIndex();
		out.write("      <spectrum id=\""+id+"\" index=\""+(spectrumCount++)+"\" defaultArrayLength=\""+n+"\">\n");
		out.write("        <cvParam cvRef=\"MS\" accession=\""+CV_MS_LEVEL+"\" name=\"ms level\" value=\"1\"/>\n");
		out.write("        <cvParam cvRef=\"MS\" accession=\""+CV_MS1_SPECTRUM+"\" name=\"MS1 spectrum\" value=\"\"/>\n");
		out.write("        <cvParam cvRef=\"MS\" accession=\""+CV_CENTROID_SPECTRUM+"\" name=\"centroid spectrum\" value=\"\"/>\n");
		out.write("        <cvParam cvRef=\"MS\" accession=\""+CV_POSITIVE_SCAN+"\" name=\"positive scan\" value=\"\"/>\n");

		out.write("        <cvParam cvRef=\"MS\" accession=\""+CV_BASE_PEAK_INTENSITY+"\" name=\"base peak intensity\" value=\""+fmtIntens(scan.getBasePeak().getIntensity())
				+"\" unitCvRef=\"MS\" unitAccession=\""+CV_DETECTOR_COUNTS_UNIT+"\" unitName=\"number of detector counts\"/>\n");
		out.write("        <cvParam cvRef=\"MS\" accession=\""+CV_TOTAL_ION_CURRENT+"\" name=\"total ion current\" value=\""+fmtIntens(scan.getTIC())+"\"/>\n");

		writeIonMobilityLimitsUserParams(scan.getIonMobilityArray());

		out.write("        <scanList count=\"1\">\n");
		out.write("          <cvParam cvRef=\"MS\" accession=\""+CV_NO_COMBINATION+"\" name=\"no combination\" value=\"\"/>\n");
		out.write("          <scan instrumentConfigurationRef=\"IC1\">\n");
		out.write("            <cvParam cvRef=\"MS\" accession=\""+CV_SCAN_START_TIME+"\" name=\"scan start time\" value=\""+fmtTimeInSec(scan.getScanStartTime())
				+"\" unitCvRef=\"UO\" unitAccession=\""+UO_SECOND+"\" unitName=\"second\"/>\n");
		if (scan.getIonInjectionTime()>0) {
			double iitMs=scan.getIonInjectionTime()*1000.0;
			out.write("            <cvParam cvRef=\"MS\" accession=\""+CV_ION_INJECTION_TIME+"\" name=\"ion injection time\" value=\""+fmtTimeInMs(iitMs)
					+"\" unitCvRef=\"UO\" unitAccession=\""+UO_MILLISECOND+"\" unitName=\"millisecond\"/>\n");
		}

		writeScanWindow(scan.getScanWindowLower(), scan.getScanWindowUpper());
		out.write("          </scan>\n");
		out.write("        </scanList>\n");

		writeBinaryDataArrayList(scan.getMassArray(), scan.getIntensityArray());
		out.write("      </spectrum>\n");
	}

	private void writeSpectrumMS2(FragmentScan scan) throws IOException {
		final int n=Math.min(scan.getMassArray().length, scan.getIntensityArray().length);
		String id="scan="+scan.getSpectrumIndex();
		out.write("      <spectrum id=\""+id+"\" index=\""+(spectrumCount++)+"\" defaultArrayLength=\""+n+"\">\n");
		out.write("        <cvParam cvRef=\"MS\" accession=\""+CV_MS_LEVEL+"\" name=\"ms level\" value=\"2\"/>\n");
		out.write("        <cvParam cvRef=\"MS\" accession=\""+CV_MSN_SPECTRUM+"\" name=\"MSn spectrum\" value=\"\"/>\n");
		out.write("        <cvParam cvRef=\"MS\" accession=\""+CV_CENTROID_SPECTRUM+"\" name=\"centroid spectrum\" value=\"\"/>\n");
		out.write("        <cvParam cvRef=\"MS\" accession=\""+CV_POSITIVE_SCAN+"\" name=\"positive scan\" value=\"\"/>\n");

		out.write("        <cvParam cvRef=\"MS\" accession=\""+CV_BASE_PEAK_INTENSITY+"\" name=\"base peak intensity\" value=\""+fmtIntens(scan.getBasePeak().getIntensity())
				+"\" unitCvRef=\"MS\" unitAccession=\""+CV_DETECTOR_COUNTS_UNIT+"\" unitName=\"number of detector counts\"/>\n");
		out.write("        <cvParam cvRef=\"MS\" accession=\""+CV_TOTAL_ION_CURRENT+"\" name=\"total ion current\" value=\""+fmtIntens(scan.getTIC())+"\"/>\n");

		writeIonMobilityLimitsUserParams(scan.getIonMobilityArray());

		out.write("        <scanList count=\"1\">\n");
		out.write("          <cvParam cvRef=\"MS\" accession=\""+CV_NO_COMBINATION+"\" name=\"no combination\" value=\"\"/>\n");
		out.write("          <scan instrumentConfigurationRef=\"IC1\">\n");
		out.write("            <cvParam cvRef=\"MS\" accession=\""+CV_SCAN_START_TIME+"\" name=\"scan start time\" value=\""+fmtTimeInSec(scan.getScanStartTime())
				+"\" unitCvRef=\"UO\" unitAccession=\""+UO_SECOND+"\" unitName=\"second\"/>\n");

		if (scan.getIonInjectionTime()>0) {
			double iitMs=scan.getIonInjectionTime()*1000.0;
			out.write("            <cvParam cvRef=\"MS\" accession=\""+CV_ION_INJECTION_TIME+"\" name=\"ion injection time\" value=\""+fmtTimeInMs(iitMs)
					+"\" unitCvRef=\"UO\" unitAccession=\""+UO_MILLISECOND+"\" unitName=\"millisecond\"/>\n");
		}

		writeScanWindow(scan.getScanWindowLower(), scan.getScanWindowUpper());
		out.write("          </scan>\n");
		out.write("        </scanList>\n");

		out.write("        <precursorList count=\"1\">\n");
		out.write("          <precursor>\n");
		out.write("              <isolationWindow>\n");
		double isolationTarget=scan.getIsolationWindowTarget();
		double isolationLowerOffset=isolationTarget-scan.getIsolationWindowLower();
		double isolationUpperOffset=scan.getIsolationWindowUpper()-isolationTarget;

		out.write("                <cvParam cvRef=\"MS\" accession=\""+CV_ISOLATION_WINDOW_TARGET_MZ+"\" name=\"isolation window target m/z\" value=\""+fmtMz(isolationTarget)
				+"\" unitCvRef=\"MS\" unitAccession=\""+CV_MZ_UNIT+"\" unitName=\"m/z\"/>\n");
		out.write("                <cvParam cvRef=\"MS\" accession=\""+CV_ISOLATION_WINDOW_LOWER_OFFSET+"\" name=\"isolation window lower offset\" value=\""+fmtMz(isolationLowerOffset)
				+"\" unitCvRef=\"MS\" unitAccession=\""+CV_MZ_UNIT+"\" unitName=\"m/z\"/>\n");
		out.write("                <cvParam cvRef=\"MS\" accession=\""+CV_ISOLATION_WINDOW_UPPER_OFFSET+"\" name=\"isolation window upper offset\" value=\""+fmtMz(isolationUpperOffset)
				+"\" unitCvRef=\"MS\" unitAccession=\""+CV_MZ_UNIT+"\" unitName=\"m/z\"/>\n");
		out.write("              </isolationWindow>\n");

		out.write("            <selectedIonList count=\"1\">\n");
		out.write("              <selectedIon>\n");
		out.write("                <cvParam cvRef=\"MS\" accession=\""+CV_SELECTED_ION_MZ+"\" name=\"selected ion m/z\" value=\""+fmtMz(scan.getPrecursorMZ())
				+"\" unitCvRef=\"MS\" unitAccession=\""+CV_MZ_UNIT+"\" unitName=\"m/z\"/>\n");
		byte z=scan.getCharge();
		if (z!=0) {
			out.write("                <cvParam cvRef=\"MS\" accession=\""+CV_CHARGE_STATE+"\" name=\"charge state\" value=\""+z+"\"/>\n");
		}
		out.write("              </selectedIon>\n");
		out.write("            </selectedIonList>\n");
		out.write("            <activation>\n");
		String act=meta.getOrDefault("activation.method", CV_BEAM_TYPE_CID);
		out.write("              <cvParam cvRef=\"MS\" accession=\""+act+"\" name=\""+cvName(act)+"\" value=\"\"/>\n");
		out.write("            </activation>\n");
		out.write("          </precursor>\n");
		out.write("        </precursorList>\n");

		writeBinaryDataArrayList(scan.getMassArray(), scan.getIntensityArray());
		out.write("      </spectrum>\n");
	}

	private void writeIonMobilityLimitsUserParams(Optional<float[]> imsOpt) throws IOException {
		if (imsOpt.isPresent()) {
			float[] a=imsOpt.get();
			double min=Double.POSITIVE_INFINITY, max=Double.NEGATIVE_INFINITY;
			for (float v : a) {
				if (v<min) min=v;
				if (v>max) max=v;
			}
			if (min<Double.POSITIVE_INFINITY&&max>Double.NEGATIVE_INFINITY) {
				out.write("        <userParam name=\"ion mobility lower limit\" value=\""+fmtIMS(min)
						+"\" type=\"xsd:double\" unitAccession=\"MS:1002814\" unitName=\"volt-second per square centimeter\"/>\n");
				out.write("        <userParam name=\"ion mobility upper limit\" value=\""+fmtIMS(max)
						+"\" type=\"xsd:double\" unitAccession=\"MS:1002814\" unitName=\"volt-second per square centimeter\"/>\n");
			}
		}
	}

	private void writeBinaryDataArrayList(double[] mz, float[] intensity) throws IOException {
		int n=Math.min(mz.length, intensity.length);
		String mz64=MzmlBinaryUtils.encodeBase64(MzmlBinaryUtils.doublesToBytes(mz, n));
		String i32=MzmlBinaryUtils.encodeBase64(MzmlBinaryUtils.floatsToBytes(intensity, n));

		out.write("        <binaryDataArrayList count=\"2\">\n");

		// m/z array (64-bit float) + m/z unit
		out.write("          <binaryDataArray encodedLength=\""+mz64.length()+"\">\n");
		out.write(
				"            <cvParam cvRef=\"MS\" accession=\""+CV_MZ_ARRAY+"\" name=\"m/z array\" value=\"\" unitCvRef=\"MS\" unitAccession=\""+CV_MZ_UNIT+"\" unitName=\"m/z\"/>\n");
		out.write("            <cvParam cvRef=\"MS\" accession=\""+CV_64_BIT_FLOAT+"\" name=\"64-bit float\" value=\"\"/>\n");
		out.write("            <cvParam cvRef=\"MS\" accession=\""+CV_NO_COMPRESSION+"\" name=\"no compression\" value=\"\"/>\n");
		out.write("            <binary>"+mz64+"</binary>\n");
		out.write("          </binaryDataArray>\n");

		// intensity array (32-bit float) + counts unit
		out.write("          <binaryDataArray encodedLength=\""+i32.length()+"\">\n");
		out.write(
				"            <cvParam cvRef=\"MS\" accession=\""+CV_INTENSITY_ARRAY+"\" name=\"intensity array\" value=\"\" unitCvRef=\"MS\" unitAccession=\""+CV_DETECTOR_COUNTS_UNIT+"\" unitName=\"number of detector counts\"/>\n");
		out.write("            <cvParam cvRef=\"MS\" accession=\""+CV_32_BIT_FLOAT+"\" name=\"32-bit float\" value=\"\"/>\n");
		out.write("            <cvParam cvRef=\"MS\" accession=\""+CV_NO_COMPRESSION+"\" name=\"no compression\" value=\"\"/>\n");
		out.write("            <binary>"+i32+"</binary>\n");
		out.write("          </binaryDataArray>\n");

		out.write("        </binaryDataArrayList>\n");
	}

	private void writeScanWindow(double lower, double upper) throws IOException {
		out.write("            <scanWindowList count=\"1\">\n");
		out.write("              <scanWindow>\n");
		out.write("                <cvParam cvRef=\"MS\" accession=\""+CV_SCAN_WINDOW_LOWER_LIMIT+"\" name=\"scan window lower limit\" value=\""+fmtMz(lower)
				+"\" unitCvRef=\"MS\" unitAccession=\""+CV_MZ_UNIT+"\" unitName=\"m/z\"/>\n");
		out.write("                <cvParam cvRef=\"MS\" accession=\""+CV_SCAN_WINDOW_UPPER_LIMIT+"\" name=\"scan window upper limit\" value=\""+fmtMz(upper)
				+"\" unitCvRef=\"MS\" unitAccession=\""+CV_MZ_UNIT+"\" unitName=\"m/z\"/>\n");
		out.write("              </scanWindow>\n");
		out.write("            </scanWindowList>\n");
	}

	private static String fmtMz(double v) {
		return String.format("%.6f", v);
	}

	private static String fmtIntens(double v) {
		return String.format("%.2f", v);
	}

	private static String fmtIMS(double v) {
		return String.format("%.3f", v);
	}

	private static String fmtTimeInSec(double v) {
		return String.format("%.3f", v);
	}

	private static String fmtTimeInMs(double v) {
		return String.format("%.3f", v);
	}

	private static String escapeXml(String s) {
		return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
	}

	private static String cvName(String accession) {
		switch (accession) {
			case CV_THERMO_RAW_FORMAT:
				return "Thermo RAW format";
			case CV_MZML_FORMAT:
				return "mzML format";
			case CV_BRUKER_YEP_FORMAT:
				return "Bruker/Agilent YEP format";
			case CV_TOF_MASS_ANALYZER:
				return "time-of-flight mass analyzer";
			case CV_ORBITRAP:
				return "orbitrap";
			case CV_BRUKER_TDF_FORMAT:
				return "Bruker TDF format";
			case CV_BRUKER_TDF_NATIVE_ID:
				return "Bruker TDF nativeID format";
			case CV_BEAM_TYPE_CID:
				return "beam-type collision-induced dissociation";
			default:
				return accession;
		}
	}

	private static String guessFileFormatAccession(String fileName, Map<String, String> meta) {
		String lower=(fileName==null?"":fileName.toLowerCase(Locale.ROOT));
		if (lower.endsWith(".raw")) return CV_THERMO_RAW_FORMAT;
		if (lower.endsWith(".mzml")) return CV_MZML_FORMAT;
		if (lower.endsWith(".yep")) return CV_BRUKER_YEP_FORMAT;
		if (lower.endsWith(".d")||lower.endsWith(".tdf")) return CV_BRUKER_TDF_FORMAT;
		return CV_MZML_FORMAT;
	}

	private static String computeSHA1Safe(String path) {
		if (path==null) return null;
		try (InputStream is=Files.newInputStream(Paths.get(path))) {
			MessageDigest md=MessageDigest.getInstance("SHA-1");
			try (DigestInputStream dis=new DigestInputStream(is, md)) {
				byte[] buf=new byte[1<<20];
				while (dis.read(buf)>=0) {
					/* consume */ }
			} catch (Exception e) {
				e.printStackTrace();
			}
			byte[] d=md.digest();
			StringBuilder sb=new StringBuilder(40);
			for (byte b : d)
				sb.append(String.format("%02x", b));
			return sb.toString();
		} catch (Exception e) {
			return null;
		}
	}
}
