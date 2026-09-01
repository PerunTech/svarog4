package com.prtech.svarog;

import java.io.File;
import java.io.FileReader;
import java.util.List;

import org.apache.logging.log4j.Logger;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.prtech.svarog_common.DbDataArray;
import com.prtech.svarog_common.DbDataObject;

public class SvJsonConf {
	private static final Logger log4j = SvConf.getLogger(SvJsonConf.class);

	public Boolean upgradeJsonConfigs() throws SvException {
		boolean retVal = false;
		File confFolder = new File("./config");
		File[] confFiles = confFolder.listFiles();
		if (confFiles == null) {
			log4j.info("Failed to load config files");
			return false;
		}
		try (SvReader svr = new SvReader(); SvWriter svw = new SvWriter()) {
			svr.setAutoCommit(false);
			svw.setAutoCommit(false);
			for (File file : confFiles) {
				if (file.isFile() && file.getName().toLowerCase().endsWith(".json")) {
					JsonObject jsonObject;
					try (FileReader reader = new FileReader(file)) {
						jsonObject = JsonParser.parseReader(reader).getAsJsonObject();
						DbDataArray dbaConf = new DbDataArray();
						if (!dbaConf.fromJson(jsonObject)) {
							log4j.info("Error converting json to DbDataArray");
							return false;
						}
						DbDataObject dboTableData = dbaConf.get(0);
						DbDataObject dboTableToOverWrite = svr.getObjectByUnqConfId(
								dboTableData.getVal("CONFIG_UNQ_ID").toString(),
								dboTableData.getVal("TABLE_NAME").toString());
						List<DbDataObject> tableRecordsList = dbaConf.getItems().subList(1, dbaConf.size());
						DbDataArray dbaTableRecords = new DbDataArray(tableRecordsList);
//						TODO: add one more check to see if the new version is bigger than the current one
						if (dbaTableRecords != null && !dbaTableRecords.isEmpty()) {
							svw.saveObject(dbaTableRecords);
						}
					} catch (IllegalStateException e) {
						// This catches cases where the JSON is valid but starts with a [ (Array)
						// instead of { (Object)
						log4j.info("Skipped " + file.getName() + " - File contains a JSON Array, not a JSON Object.");
					} catch (Exception e) {
						log4j.info("Error processing " + file.getName() + ": " + e.getMessage());
					}
				}
			}
//			svw.dbCommit();
			retVal = true;
		}
		return retVal;
	}
}
