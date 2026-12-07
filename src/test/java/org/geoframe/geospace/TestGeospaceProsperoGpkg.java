/*
 * GNU GPL v3 License
 *
 * Copyright 2019 Concetta D'Amato
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package org.geoframe.geospace;

import java.io.File;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;

import org.geoframe.whetgeo1d.core.equationstate.EquationStateFactory.StateEquationModel;
import org.geoframe.closureequation.conductivitymodel.ConductivityEquationFactory.CE_MODEL;
import org.geoframe.closureequation.interfaceconductivity.SimpleInterfaceConductivityFactory.SIC_TYPE;
import org.geoframe.closureequation.closureequation.SoilWaterRetentionCurveFactory.SWRC_MODEL;
import org.geoframe.closureequation.conductivitymodel.UnsaturatedHydraulicConductivityTemperatureFactory.UHC_TEMPERATURE_MODEL;
import org.geoframe.brokergeo.core.fluxsplit.FluxSplitMethod;
import org.geoframe.brokergeo.core.state.BGCurrentStepInput;
import org.geoframe.brokergeo.core.state.BGProblemQuantities;
import org.geoframe.brokergeo.io.BrokerGeoOutputsHandler;
import org.geoframe.brokergeo.solvers.ETsBrokerTwoFluxesSolverMain;
import org.geoframe.geoet.core.config.Leaf;
import org.geoframe.geoet.core.config.Parameters;
import org.geoframe.geoet.core.state.ETCurrentStepInput;
import org.geoframe.geoet.core.state.ETProblemQuantities;
import org.geoframe.geoet.io.GeoetInputsHandler;
import org.geoframe.geoet.io.GeoetOutputsHandler;
import org.geoframe.geoet.io.InputPreprocessor;
import org.geoframe.geoet.solvers.JarvisStressFactorSolver;
import org.geoframe.geoet.solvers.PenmanMonteithFAOSoilEvaporationSolverWithCanopy;
import org.geoframe.geoet.solvers.ProsperoSolver;
import org.geoframe.geoet.solvers.RootDensitySolver;
import org.geoframe.geoet.solvers.TotalEvapoTranspirationSolver;
import org.geoframe.whetgeo1d.core.boundaryconditions.IBoundaryCondition.RichardsBoundaryConditionType;
import org.geoframe.whetgeo1d.io.Whetgeo1DInputsHandler;
import org.geoframe.whetgeo1d.io.Whetgeo1DOutputsHandler;
import org.geoframe.whetgeo1d.solvers.RichardsSolverWithRootWaterUptake1D;
import org.hortonmachine.dbs.compat.ADb;
import org.hortonmachine.dbs.compat.EDb;
import org.hortonmachine.gears.libs.monitor.LogProgressMonitor;
import org.hortonmachine.gears.utils.time.ETimeUtilities;
import org.hortonmachine.gears.utils.time.UtcTimeUtilities;

/**
 * Full-stack GEOSPACE-1D coupling: WHETGEO-1D's root-water-uptake Richards
 * solver, driven each step by GEOET's root-density/Jarvis-stress/Prospero
 * (transpiration) + Penman-Monteith-FAO (soil evaporation under canopy)
 * solvers and BrokerGEO's two-flux broker. Scenario producing an
 * evaporation/transpiration split rather than one combined ET.
 *
 * @author Concetta D'Amato, Niccolo' Tubini, Michele Bottazzi and Riccardo Rigon
 * @author Andrea Antonello
 */
public class TestGeospaceProsperoGpkg extends GeospaceTestCase {

	public void testProspero() throws Exception {

		String startDate = "2015-04-01 00:00";
		String endDate = "2015-06-01 02:00";

		String inputsPath = getRes("/input/gpkg/CavoneProspero.gpkg");
		String outputPath = getTmpPath("CavoneProsperoOutput", ".gpkg");
		new File(outputPath).delete();

		try (ADb inDb = EDb.GEOPACKAGE.getDb()) {
			inDb.open(inputsPath);

			var whetgeoIn = new Whetgeo1DInputsHandler(inDb);
			whetgeoIn.read();
			var geoetIn = new GeoetInputsHandler(inDb);
			geoetIn.read();

			int KMAX = whetgeoIn.KMAX;
			int KREAL = KMAX - 1; // real soil cells, excludes the pond pseudo-cell
			double rootDepth = geoetIn.getParameterDouble(GeoetInputsHandler.PARAM_ROOTS_DEPTH);
			double etaE = geoetIn.getParameterDouble("jarvisEtaE");

			var topBC = RichardsBoundaryConditionType.TOP_COUPLED;
			var bottomBC = RichardsBoundaryConditionType.BOTTOM_FREE_DRAINAGE;

			// ---- WHETGEO-1D: Richards with root water uptake ----
			RichardsSolverWithRootWaterUptake1D richards = new RichardsSolverWithRootWaterUptake1D();
			richards.z = whetgeoIn.z;
			richards.spaceDeltaZ = whetgeoIn.spaceDelta;
			richards.psiIC = whetgeoIn.psi;
			richards.temperature = whetgeoIn.temperatureIC;
			richards.controlVolume = whetgeoIn.controlVolume;
			richards.ks = whetgeoIn.Ks;
			richards.thetaS = whetgeoIn.thetaS;
			richards.thetaR = whetgeoIn.thetaR;
			richards.thetaWP = whetgeoIn.thetaWP;
			richards.thetaFC = whetgeoIn.thetaFC;
			richards.par1SWRC = whetgeoIn.par1SWRC;
			richards.par2SWRC = whetgeoIn.par2SWRC;
			richards.par3SWRC = whetgeoIn.par3SWRC;
			richards.par4SWRC = whetgeoIn.par4SWRC;
			richards.par5SWRC = whetgeoIn.par5SWRC;
			richards.alphaSpecificStorage = whetgeoIn.alphaSS;
			richards.betaSpecificStorage = whetgeoIn.betaSS;
			richards.inEquationStateID = whetgeoIn.equationStateID;
			richards.inParameterID = whetgeoIn.parameterID;
			richards.beta0 = -766.45;
			richards.referenceTemperatureSWRC = 293.15;
			richards.maxPonding = 0.0;
			richards.closureEquationModel = new SWRC_MODEL[] { SWRC_MODEL.WATER_DEPTH, SWRC_MODEL.VAN_GENUCHTEN };
			richards.equationStateModel = new StateEquationModel[] { StateEquationModel.WATER_DEPTH, StateEquationModel.VAN_GENUCHTEN };
			richards.hydraulicConductivityModel = new CE_MODEL[] { null, CE_MODEL.MUALEM_VAN_GENUCHTEN };
			richards.hydraulicConductivityTemperatureModel = UHC_TEMPERATURE_MODEL.NOTEMPERATURE;
			richards.interfaceHydraulicConductivityType = SIC_TYPE.MAX;
			richards.topBCType = topBC;
			richards.bottomBCType = bottomBC;
			richards.delta = 0;
			richards.tTimeStep = 3600;
			richards.timeDelta = 3600;
			richards.newtonTolerance = Math.pow(10, -9);
			richards.nestedNewton = 1;
			richards.picardIteration = 1;
			richards.stationID = 0;

			// ---- GEOET: root density + Jarvis stress factor + Prospero + soil evaporation ----
			var geoetInput = new ETCurrentStepInput();
			var geoetVars = new ETProblemQuantities();
			geoetVars.rootDepth = rootDepth;
			geoetInput.z = richards.z;
			geoetInput.rootDensityIC = geoetIn.rootDensityIC;
			geoetInput.time = 3600;

			InputPreprocessor inputPreprocessor = new InputPreprocessor();
			inputPreprocessor.parameters = new Parameters();
			inputPreprocessor.variables = geoetVars;
			inputPreprocessor.input = geoetInput;
			inputPreprocessor.z = richards.z;
			inputPreprocessor.rootIC = geoetIn.rootDensityIC;
			inputPreprocessor.rootDepth = rootDepth;
			inputPreprocessor.tStartDate = startDate;
			inputPreprocessor.temporalStep = 60;
			inputPreprocessor.elevation = geoetIn.getParameterDouble(GeoetInputsHandler.PARAM_ELEVATION);
			inputPreprocessor.latitude = geoetIn.getParameterDouble(GeoetInputsHandler.PARAM_LATITUDE);
			inputPreprocessor.longitude = geoetIn.getParameterDouble(GeoetInputsHandler.PARAM_LONGITUDE);
			inputPreprocessor.canopyHeight = geoetIn.getParameterDouble(GeoetInputsHandler.PARAM_CANOPY_HEIGHT);
			inputPreprocessor.ID = 0;

			RootDensitySolver rootDensitySolver = new RootDensitySolver();
			rootDensitySolver.input = geoetInput;
			rootDensitySolver.variables = geoetVars;
			rootDensitySolver.rootDensityModel = "CostantMethod";

			JarvisStressFactorSolver jarvis = new JarvisStressFactorSolver();
			jarvis.input = geoetInput;
			jarvis.variables = geoetVars;
			jarvis.thetaWp = whetgeoIn.thetaWP;
			jarvis.thetaFc = whetgeoIn.thetaFC;
			jarvis.z = richards.z;
			jarvis.deltaZ = whetgeoIn.spaceDelta;
			jarvis.ID = whetgeoIn.parameterID;
			jarvis.etaE = etaE;
			jarvis.stressFactorModel = "LinearStressFactor";
			jarvis.representativeTranspirationSFModel = "RootDensityWeightedMethod";
			jarvis.representativeEvaporationSFModel = "AverageMethod";
			jarvis.alpha = geoetIn.getParameterDouble(GeoetInputsHandler.PARAM_ALPHA);
			jarvis.thetaR = geoetIn.getParameterDouble(GeoetInputsHandler.PARAM_THETA);
			jarvis.VPD0 = geoetIn.getParameterDouble(GeoetInputsHandler.PARAM_VPD0);
			jarvis.T0 = geoetIn.getParameterDouble(GeoetInputsHandler.PARAM_T0);
			jarvis.Tl = geoetIn.getParameterDouble(GeoetInputsHandler.PARAM_TL);
			jarvis.Th = geoetIn.getParameterDouble(GeoetInputsHandler.PARAM_TH);
			jarvis.useRadiationStress = geoetIn.getParameterInt(GeoetInputsHandler.PARAM_USE_RADIATION_STRESS) != 0;
			jarvis.useTemperatureStress = geoetIn.getParameterInt(GeoetInputsHandler.PARAM_USE_TEMPERATURE_STRESS) != 0;
			jarvis.useVDPStress = geoetIn.getParameterInt(GeoetInputsHandler.PARAM_USE_VDP_STRESS) != 0;
			jarvis.useWaterStress = geoetIn.getParameterInt(GeoetInputsHandler.PARAM_USE_WATER_STRESS) != 0;

			Leaf leaf = new Leaf();
			ProsperoSolver prospero = new ProsperoSolver();
			prospero.input = geoetInput;
			prospero.variables = geoetVars;
			prospero.parameters = new Parameters();
			prospero.leafparameters = leaf;
			prospero.typeOfCanopy = geoetIn.getParameterString(GeoetInputsHandler.PARAM_TYPE_OF_CANOPY);

			PenmanMonteithFAOSoilEvaporationSolverWithCanopy pmSoilEvaporation = new PenmanMonteithFAOSoilEvaporationSolverWithCanopy();
			pmSoilEvaporation.input = geoetInput;
			pmSoilEvaporation.variables = geoetVars;
			pmSoilEvaporation.parameters = new Parameters();

			TotalEvapoTranspirationSolver totalEvapoTranspiration = new TotalEvapoTranspirationSolver();
			totalEvapoTranspiration.input = geoetInput;
			totalEvapoTranspiration.variables = geoetVars;
			totalEvapoTranspiration.parameters = new Parameters();

			// ---- BrokerGEO: splits the coupled transpiration+evaporation across the root/evap zones ----
			var brokerInput = new BGCurrentStepInput();
			var brokerVars = new BGProblemQuantities();
			brokerInput.z = richards.z;
			brokerInput.deltaZ = whetgeoIn.spaceDelta;
			brokerInput.etaR = rootDepth;
			brokerInput.etaE = etaE;

			ETsBrokerTwoFluxesSolverMain broker = new ETsBrokerTwoFluxesSolverMain();
			broker.input = brokerInput;
			broker.variables = brokerVars;
			broker.representativeEsModel = FluxSplitMethod.AVERAGE_WATER_WEIGHTED;
			broker.representativeTsModel = FluxSplitMethod.ROOT_WATER_WEIGHTED;
			broker.useWaterStress = jarvis.useWaterStress;

			double[] stressedETsForNextStep = new double[KMAX];

			double maxAbsWaterVolumeError = 0.0;
			double maxThetaBoundsViolation = 0.0;
			double maxThetaWpViolation = 0.0;
			double cumulativeET = 0.0;

			ADb outDb = EDb.GEOPACKAGE.getDb();
			outDb.open(outputPath);

			try (whetgeoIn;
					geoetIn;
					outDb;
					var topBCIterator = whetgeoIn.iterateTimeseries("timeseries_topBC", startDate, endDate, 500);
					var bottomBCIterator = whetgeoIn.iterateTimeseries("timeseries_bottomBC", startDate, endDate, 500);
					var airTempIterator = geoetIn.iterateTimeseries(GeoetInputsHandler.VAR_AIR_TEMPERATURE, startDate,
							endDate, 500);
					var windIterator = geoetIn.iterateTimeseries(GeoetInputsHandler.VAR_WIND_VELOCITY, startDate,
							endDate, 500);
					var humidityIterator = geoetIn.iterateTimeseries(GeoetInputsHandler.VAR_RELATIVE_HUMIDITY, startDate,
							endDate, 500);
					var swDirectIterator = geoetIn.iterateTimeseries(GeoetInputsHandler.VAR_SHORT_WAVE_RADIATION_DIRECT,
							startDate, endDate, 500);
					var swDiffuseIterator = geoetIn.iterateTimeseries(GeoetInputsHandler.VAR_SHORT_WAVE_RADIATION_DIFFUSE,
							startDate, endDate, 500);
					var lwIterator = geoetIn.iterateTimeseries(GeoetInputsHandler.VAR_LONG_WAVE_RADIATION, startDate,
							endDate, 500);
					var laiIterator = geoetIn.iterateTimeseries(GeoetInputsHandler.VAR_LEAF_AREA_INDEX, startDate,
							endDate, 500);
					var netRadIterator = geoetIn.iterateTimeseries(GeoetInputsHandler.VAR_NET_RADIATION, startDate,
							endDate, 500);
					var soilFluxIterator = geoetIn.iterateTimeseries(GeoetInputsHandler.VAR_SOIL_FLUX, startDate,
							endDate, 500);
					var pressureIterator = geoetIn.iterateTimeseries(GeoetInputsHandler.VAR_ATMOSPHERIC_PRESSURE,
							startDate, endDate, 500);
					var whetgeoOut = new Whetgeo1DOutputsHandler(outDb, 500);
					var brokerOut = new BrokerGeoOutputsHandler(outDb, 500);
					var geoetOut = new GeoetOutputsHandler(outDb, 500)) {

				whetgeoOut.describe(whetgeoIn, topBC, bottomBC);

				brokerOut.eta = Arrays.copyOf(whetgeoIn.eta, KREAL);

				var pm = new LogProgressMonitor("TestGeospaceProsperoGpkg");
				pm.beginTask(" -> Running GEOSPACE-1D full-stack test", -1);
				int iteration = 0;
				while (topBCIterator.next() && bottomBCIterator.next() && airTempIterator.next()
						&& windIterator.next() && humidityIterator.next() && swDirectIterator.next()
						&& swDiffuseIterator.next() && lwIterator.next() && laiIterator.next()
						&& netRadIterator.next() && soilFluxIterator.next() && pressureIterator.next()) {

					long timestamp = topBCIterator.timestamp();

					// ---- Richards: solves using the broker's PREVIOUS-step stressedETs (lagged
					// coupling) ----
					richards.inTopBC = new HashMap<>(Map.of(richards.stationID, topBCIterator.values()));
					richards.inBottomBC = new HashMap<>(Map.of(richards.stationID, bottomBCIterator.values()));
					richards.inCurrentDate = ETimeUtilities.INSTANCE.TIME_FORMATTER_UTC.format(new Date(timestamp));
					richards.stressedETs = stressedETsForNextStep;

					richards.solve();

					maxAbsWaterVolumeError = Math.max(maxAbsWaterVolumeError, Math.abs(richards.outErrorVolume));

					// ---- GEOET + Broker: fed by THIS step's freshly computed theta, feeding the
					// NEXT Richards call ----
					inputPreprocessor.inAirTemperature = new HashMap<>(Map.of(0, airTempIterator.values()));
					inputPreprocessor.inWindVelocity = new HashMap<>(Map.of(0, windIterator.values()));
					inputPreprocessor.inRelativeHumidity = new HashMap<>(Map.of(0, humidityIterator.values()));
					inputPreprocessor.inShortWaveRadiationDirect = new HashMap<>(Map.of(0, swDirectIterator.values()));
					inputPreprocessor.inShortWaveRadiationDiffuse = new HashMap<>(Map.of(0, swDiffuseIterator.values()));
					inputPreprocessor.inLongWaveRadiation = new HashMap<>(Map.of(0, lwIterator.values()));
					inputPreprocessor.inLeafAreaIndex = new HashMap<>(Map.of(0, laiIterator.values()));
					inputPreprocessor.inNetRadiation = new HashMap<>(Map.of(0, netRadIterator.values()));
					inputPreprocessor.inSoilFlux = new HashMap<>(Map.of(0, soilFluxIterator.values()));
					inputPreprocessor.inAtmosphericPressure = new HashMap<>(Map.of(0, pressureIterator.values()));
					inputPreprocessor.process();

					rootDensitySolver.solve();

					jarvis.theta = richards.outWaterContent;
					jarvis.solve();

					prospero.stressSun = jarvis.stressSun;
					prospero.stressShade = jarvis.stressShade;
					prospero.process();

					pmSoilEvaporation.evaporationStressWater = jarvis.evaporationStressWater;
					pmSoilEvaporation.process();

					totalEvapoTranspiration.evaporation = pmSoilEvaporation.evaporation;
					totalEvapoTranspiration.transpiration = prospero.transpiration;
					totalEvapoTranspiration.process();

					brokerInput.transpiration = prospero.transpiration;
					brokerInput.evaporation = pmSoilEvaporation.evaporation;
					brokerInput.rootDensity = rootDensitySolver.defRootDensity;
					brokerInput.GnT = jarvis.GnT;
					brokerInput.GnE = jarvis.GnE;
					brokerInput.g = jarvis.g;

					broker.solve();

					stressedETsForNextStep = Arrays.copyOf(broker.StressedETs, KMAX);
					cumulativeET += geoetVars.evapoTranspiration;

					for (int i = 0; i < KREAL; i++) {
						int pid = whetgeoIn.parameterID[i];
						double theta = richards.outWaterContent[i];
						maxThetaWpViolation = Math.max(maxThetaWpViolation, whetgeoIn.thetaWP[pid] - theta);
						double boundsViolation = Math.max(whetgeoIn.thetaR[pid] - theta,
								theta - whetgeoIn.thetaS[pid]);
						maxThetaBoundsViolation = Math.max(maxThetaBoundsViolation, boundsViolation);
					}

					// ---- write outputs: standard WHETGEO-1D tables + BrokerGEO's/GEOET's own
					// uptake/ET tables (the split evaporation/transpiration columns get real
					// non-trivial values here, unlike the combined-only PriestleyTaylor/
					// PenmanMonteithFAO scenarios) ----
					whetgeoOut.timestamp = timestamp;
					whetgeoOut.theta = richards.outWaterContent;
					whetgeoOut.waterSuction = richards.outWaterSuctions;
					whetgeoOut.darcyVelocity = richards.outDarcyVelocity;
					whetgeoOut.errorVolume = richards.outErrorVolume;
					whetgeoOut.topBC = richards.outTopBCValue;
					whetgeoOut.bottomBC = richards.outBottomBCValue;
					whetgeoOut.write();

					brokerOut.timestamp = timestamp;
					brokerOut.stressedETs = Arrays.copyOf(broker.StressedETs, KREAL);
					brokerOut.writeStep();

					geoetOut.timestamp = timestamp;
					geoetOut.evapoTranspiration = geoetVars.evapoTranspiration;
					geoetOut.fluxEvapoTranspiration = geoetVars.fluxEvapoTranspiration;
					geoetOut.evaporation = geoetVars.evaporation;
					geoetOut.fluxEvaporation = geoetVars.fluxEvaporation;
					geoetOut.transpiration = geoetVars.transpiration;
					geoetOut.fluxTranspiration = geoetVars.fluxTranspiration;
					geoetOut.write();

					if (iteration++ % 100 == 0) {
						pm.message(" -> processed timestamp " + UtcTimeUtilities.quickToString(timestamp));
					}
				}
				pm.done();
			}

			assertTrue("water volume balance residual too large: " + maxAbsWaterVolumeError,
					maxAbsWaterVolumeError < 1e-6);
			assertTrue("water content left its physical thetaR..thetaS bounds by " + maxThetaBoundsViolation,
					maxThetaBoundsViolation < 2e-3);
			assertTrue("water content dropped below thetaWP (root-uptake clamp failed) by " + maxThetaWpViolation,
					maxThetaWpViolation < 1e-6);
			assertTrue("coupled ET was never positive over the whole run - the stack looks like a no-op",
					cumulativeET > 0);

			// output/GEOSPACE/*_waterstress_test02.csv are real, already-committed runs of
			// the OLD test this one replaces (same site, same date range, same
			// lab="waterstress"/lab2="test02" naming).
			assertGpkgColumnMatchesGolden("/golden/TestGeospaceProsperoGpkg/EvapoTranspiration.csv", outputPath,
					"geoframe_geoet_output_results", "timestamp", "evapo_transpiration");
			assertGpkgColumnMatchesGolden("/golden/TestGeospaceProsperoGpkg/FluxEvapoTranspiration.csv", outputPath,
					"geoframe_geoet_output_results", "timestamp", "flux_evapo_transpiration");
			assertGpkgColumnMatchesGolden("/golden/TestGeospaceProsperoGpkg/Transpiration.csv", outputPath,
					"geoframe_geoet_output_results", "timestamp", "transpiration");
			assertGpkgColumnMatchesGolden("/golden/TestGeospaceProsperoGpkg/FluxTranspiration.csv", outputPath,
					"geoframe_geoet_output_results", "timestamp", "flux_transpiration");
			assertGpkgColumnMatchesGolden("/golden/TestGeospaceProsperoGpkg/Evaporation.csv", outputPath,
					"geoframe_geoet_output_results", "timestamp", "evaporation");
			assertGpkgColumnMatchesGolden("/golden/TestGeospaceProsperoGpkg/FluxEvaporation.csv", outputPath,
					"geoframe_geoet_output_results", "timestamp", "flux_evaporation");
		}
	}
}
