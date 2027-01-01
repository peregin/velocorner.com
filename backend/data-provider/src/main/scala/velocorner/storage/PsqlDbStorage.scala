package velocorner.storage

import java.util.concurrent.Executors
import cats.data.OptionT
import cats.effect.IO
import cats.implicits._
import com.typesafe.scalalogging.LazyLogging
import com.zaxxer.hikari.HikariDataSource
import org.typelevel.doobie._
import org.typelevel.doobie.implicits._
// needed for sql interpolator when filtering on start date on activity (or DateTime in general)
import org.typelevel.doobie.postgres.implicits._
import velocorner.model.ActionType
import org.flywaydb.core.Flyway
import org.joda.time.DateTime
import org.postgresql.util.PGobject
import play.api.libs.json.{Reads, Writes}
import velocorner.api.{Account, Achievement, ActivityRoute, AthletePerformanceAnalysis}
import velocorner.api.strava.Activity
import velocorner.model.strava.Gear
import velocorner.util.JsonIo

import java.time.ZoneId
import scala.collection.mutable
import scala.reflect.ClassTag
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.{ExecutionContext, Future}

// for kestrel combinator
import mouse.all._

//noinspection TypeAnnotation
class PsqlDbStorage(dbUrl: String, dbUser: String, dbPassword: String, flywayLocation: String = "psql/migration") extends Storage[Future] with LazyLogging {

  private[storage] val dataSource = new HikariDataSource()
  dataSource.setDriverClassName("org.postgresql.Driver")
  dataSource.setJdbcUrl(dbUrl)
  dataSource.setUsername(dbUser)
  dataSource.setPassword(dbPassword)
  dataSource.setMaximumPoolSize(5)
  dataSource.setMinimumIdle(2)
  dataSource.setPoolName("hikari-db-pool")
  dataSource.setAutoCommit(true)

  private[storage] val connectExecutor = Executors.newFixedThreadPool(
    5,
    (r: Runnable) => new Thread(r, "connect ec") <| (_.setDaemon(true))
  )
  private val connectEC = ExecutionContext.fromExecutor(connectExecutor)
  private lazy val transactor = Transactor.fromDataSource[IO](
    dataSource = dataSource,
    connectEC = connectEC
  )

  def playJsonMeta[A: {Reads, Writes, ClassTag}]: Meta[A] = Meta.Advanced
    .other[PGobject]("jsonb")
    .timap[A] { pgo =>
      JsonIo.read[A](pgo.getValue)
    } { json =>
      val o = new PGobject
      o.setType("jsonb")
      o.setValue(JsonIo.write[A](json))
      o
    }

  private implicit val activityMeta: Meta[Activity] = playJsonMeta[Activity]
  private implicit val activityRouteMeta: Meta[ActivityRoute] = playJsonMeta[ActivityRoute]
  private implicit val accountMeta: Meta[Account] = playJsonMeta[Account]
  private implicit val gearMeta: Meta[Gear] = playJsonMeta[Gear]
  // doobie/joda/ts
  private implicit val jodaDateTimeMeta: Meta[DateTime] =
    Meta[java.sql.Timestamp].timap(ts => new DateTime(ts.getTime))(dt => new java.sql.Timestamp(dt.getMillis))

  implicit class ConnectionIOOps[T](cio: ConnectionIO[T]) {
    def transactToFuture: Future[T] = cio.transact(transactor).unsafeToFuture()(using cats.effect.unsafe.implicits.global)
  }

  // to access it from the migration
  def toFuture[T](cio: ConnectionIO[T]): Future[T] = cio.transactToFuture

  private val activityReads = mutable.Map.empty[(Long, String), Future[Iterable[Activity]]]

  override def storeActivity(activities: Iterable[Activity]): Future[Unit] = {
    val athleteIds = activities.iterator.map(_.athlete.id).toSet
    activities
      .map { a =>
        sql"""insert into activity (id, type, athlete_id, data)
           |values(${a.id}, ${a.`type`}, ${a.athlete.id}, $a) on conflict(id)
           |do update set type = ${a.`type`}, athlete_id = ${a.athlete.id}, data = $a
           |""".stripMargin.update.run.void
      }
      .toList
      .traverse(identity)
      .void
      .transactToFuture
      .map { _ =>
        // After a save, detach pending reads for all types because an activity can change type.
        activityReads.synchronized {
          activityReads.filterInPlace((key, _) => !athleteIds.contains(key._1))
        }
      }
  }

  override def listActivityTypes(athleteId: Long): Future[Iterable[String]] =
    sql"""select type as name, count(*) as counter from activity
         |where athlete_id = $athleteId
         |group by name
         |order by counter desc
         |""".stripMargin.query[String].to[List].transactToFuture

  override def listActivityYears(athleteId: Long, activityType: String): Future[Iterable[Int]] =
    sql"""select distinct extract(year from (data->>'start_date')::timestamp) as years from activity
         |where athlete_id = $athleteId and type = $activityType
         |order by years desc
         |""".stripMargin.query[Int].to[List].transactToFuture

  override def listAllActivities(
      athleteId: Long,
      activityType: String
  ): Future[Iterable[Activity]] = activityReads.synchronized {
    // Concurrent statistics requests for the same athlete and type share one query and JSON decode.
    val key = (athleteId, activityType)
    activityReads.get(key).filterNot(_.isCompleted).getOrElse {
      val read = sql"""select data from activity
                      |where athlete_id = $athleteId and type = $activityType
                      |""".stripMargin.query[Activity].to[List].transactToFuture
      activityReads(key) = read
      read.onComplete { _ =>
        activityReads.synchronized {
          // Only remove this read because a refresh may have started a newer one for the same key.
          if (activityReads.get(key).contains(read)) activityReads.remove(key)
        }
      }
      read
    }
  }

  override def listYtdActivities(athleteId: Long, activityType: String, year: Int): Future[Iterable[Activity]] =
    sql"""select data from activity
         |where athlete_id = $athleteId and type = $activityType
         |and extract(year from (data->>'start_date')::timestamp) = $year
         |""".stripMargin.query[Activity].to[List].transactToFuture

  override def listActivities(
      athleteId: Long,
      from: DateTime,
      to: DateTime
  ): Future[Iterable[Activity]] = {
    val fromDate = java.time.OffsetDateTime.ofInstant(java.time.Instant.ofEpochMilli(from.getMillis), ZoneId.of("UTC"))
    val toDate = java.time.OffsetDateTime.ofInstant(java.time.Instant.ofEpochMilli(to.getMillis), ZoneId.of("UTC"))
    sql"""select data from activity
         |where athlete_id = $athleteId
         |and cast(data->>'start_date' as timestamp) > $fromDate
         |and cast(data->>'start_date' as timestamp) < $toDate
         |order by data->>'start_date' desc
         |""".stripMargin.query[Activity].to[List].transactToFuture
  }

  override def listRecentActivities(
      athleteId: Long,
      limit: Int
  ): Future[Iterable[Activity]] =
    sql"""select data from activity
         |where athlete_id = $athleteId
         |order by data->>'start_date' desc
         |limit $limit
         |""".stripMargin.query[Activity].to[List].transactToFuture

  override def listTopActivities(
      athleteId: Long,
      actionType: ActionType.Entry,
      activityType: String,
      limit: Int
  ): Future[Iterable[Activity]] = {
    val orderClause = actionType match {
      case ActionType.Distance  => "(data->>'distance')::numeric desc"
      case ActionType.Elevation => "(data->>'total_elevation_gain')::numeric desc"
    }
    val sql = fr"""select data from activity
         |where athlete_id = $athleteId and type = $activityType
         |order by """.stripMargin ++ Fragment.const(orderClause) ++ fr"limit $limit"
    sql.query[Activity].to[List].transactToFuture
  }

  override def suggestActivities(
      snippet: String,
      athleteId: Long,
      max: Int
  ): Future[Iterable[Activity]] = {
    val searchPattern = "%" + snippet.toLowerCase + "%"
    sql"""select data from activity
         |where athlete_id = $athleteId and lower(data->>'name') like $searchPattern
         |order by data->>'start_date' desc
         |limit $max
         |""".stripMargin.query[Activity].to[List].transactToFuture
  }

  override def activityTitles(athleteId: Long, max: Int): Future[Iterable[String]] =
    sql"""select data->>'name' from activity
         |where athlete_id = $athleteId
         |order by data->>'start_date' desc
         |limit $max""".stripMargin.query[String].to[List].transactToFuture

  override def getLastActivity(athleteId: Long): Future[Option[Activity]] =
    sql"""select data from activity
         |where athlete_id = $athleteId
         |order by data->>'start_date' desc
         |limit 1""".stripMargin.query[Activity].option.transactToFuture

  override def getActivity(id: Long): Future[Option[Activity]] =
    sql"""select data from activity where id = $id
         |""".stripMargin.query[Activity].option.transactToFuture

  override def getActivityRoute(activityId: Long, athleteId: Long): Future[Option[ActivityRoute]] =
    sql"""select data from activity_route
         |where activity_id = $activityId and athlete_id = $athleteId
         |""".stripMargin.query[ActivityRoute].option.transactToFuture

  override def storeActivityRoute(route: ActivityRoute, athleteId: Long): Future[Unit] =
    sql"""insert into activity_route (activity_id, athlete_id, source, updated_at, data)
         |values(${route.activityId}, $athleteId, ${route.source}, ${DateTime.now()}, $route)
         |on conflict(activity_id)
         |do update set athlete_id = $athleteId, source = ${route.source}, updated_at = ${DateTime.now()}, data = $route
         |""".stripMargin.update.run.void.transactToFuture

  override def getAccountStorage: AccountStorage[Future] = accountStorage

  private lazy val accountStorage = new AccountStorage[Future] {
    override def store(a: Account): Future[Unit] =
      sql"""insert into account (athlete_id, data)
           |values(${a.athleteId}, $a) on conflict(athlete_id)
           |do update set data = $a
           |""".stripMargin.update.run.void.transactToFuture

    override def getAccount(id: Long): Future[Option[Account]] =
      sql"""select data from account where athlete_id = $id
           |""".stripMargin.query[Account].option.transactToFuture
  }

  // gears
  override def getGearStorage: GearStorage[Future] = gearStorage

  private lazy val gearStorage = new GearStorage[Future] {
    override def store(gear: Gear, gearType: Gear.Entry, athleteId: Long): Future[Unit] =
      sql"""insert into gear (id, type, data, athlete_id)
           |values(${gear.id}, ${gearType.toString}, $gear, $athleteId) on conflict(id)
           |do update set data = $gear, athlete_id = $athleteId
           |""".stripMargin.update.run.void.transactToFuture

    override def getGear(id: String): Future[Option[Gear]] =
      sql"""select data from gear where id = $id
           |""".stripMargin.query[Gear].option.transactToFuture

    override def listGears(athleteId: Long): Future[Iterable[Gear]] =
      sql"""select data from gear where athlete_id = $athleteId
           |""".stripMargin.query[Gear].to[List].transactToFuture
  }

  override def getAchievementStorage: AchievementStorage[Future] = achievementStorage

  private lazy val achievementStorage = new AchievementStorage[Future] {

    def metricOf(
        field: String,
        athleteId: Long,
        activityType: String,
        mapperFunc: Activity => Option[Double],
        max: Boolean = true
    ): Future[Option[Achievement]] = {
      // implicit val han = LogHandler.jdkLogHandler
      val minMax = max.fold("desc", "asc")
      val clause =
        s" and cast(data->>'$field' as numeric) is not null order by cast(data->>'$field' as numeric) $minMax limit 1"
      val fragment =
        fr"select data from activity where athlete_id = $athleteId and type = $activityType" ++ Fragment.const(clause)
      val result = for {
        activity <- OptionT(fragment.query[Activity].option.transactToFuture)
        metric <- OptionT(Future(mapperFunc(activity)))
      } yield Achievement(
        value = metric,
        activityId = activity.id,
        activityName = activity.name,
        activityTime = activity.start_date
      )
      result.value
    }

    override def maxAverageSpeed(athleteId: Long, activity: String): Future[Option[Achievement]] =
      metricOf("average_speed", athleteId, activity, _.average_speed.map(_.toDouble))

    override def maxDistance(athleteId: Long, activity: String): Future[Option[Achievement]] =
      metricOf("distance", athleteId, activity, _.distance.toDouble.some)

    override def maxTime(athleteId: Long, activity: String): Future[Option[Achievement]] =
      metricOf("moving_time", athleteId, activity, _.moving_time.toDouble.some)

    override def maxElevation(athleteId: Long, activity: String): Future[Option[Achievement]] =
      metricOf("total_elevation_gain", athleteId, activity, _.total_elevation_gain.toDouble.some)

    override def maxHeartRate(athleteId: Long, activity: String): Future[Option[Achievement]] =
      metricOf("max_heartrate", athleteId, activity, _.max_heartrate.map(_.toDouble))

    override def maxAverageHeartRate(athleteId: Long, activity: String): Future[Option[Achievement]] =
      metricOf("average_heartrate", athleteId, activity, _.average_heartrate.map(_.toDouble))

    override def maxAveragePower(athleteId: Long, activity: String): Future[Option[Achievement]] =
      metricOf("average_watts", athleteId, activity, _.average_watts.map(_.toDouble))

    override def minAverageTemperature(athleteId: Long, activity: String): Future[Option[Achievement]] =
      metricOf("average_temp", athleteId, activity, _.average_temp.map(_.toDouble), max = false)

    override def maxAverageTemperature(athleteId: Long, activity: String): Future[Option[Achievement]] =
      metricOf("average_temp", athleteId, activity, _.average_temp.map(_.toDouble))
  }

  override def getAdminStorage: AdminStorage[Future] = adminStorage
  private lazy val adminStorage = new AdminStorage[Future] {
    override def countAccounts: Future[Long] = count("account")

    override def countActivities: Future[Long] = count("activity")

    private def count(table: String): Future[Long] = {
      val fr = fr"select count(*) from" ++ Fragment.const(table)
      fr.query[Long].unique.transactToFuture
    }

    override def countActiveAccounts: Future[Long] =
      sql"""select count(*) from account
           |where cast(data->>'lastUpdate' as timestamp) > current_date - interval '90' day
           |""".stripMargin.query[Long].unique.transactToFuture

  }

  override def getAthletePerformanceAnalysisStorage: AthletePerformanceAnalysisStorage[Future] = athletePerformanceAnalysisStorage

  private lazy val athletePerformanceAnalysisStorage = new AthletePerformanceAnalysisStorage[Future] {

    override def latest(athleteId: Long): Future[Option[AthletePerformanceAnalysis]] =
      sql"""select athlete_id, fingerprint, based_on, summary, created_at
           |from athlete_performance_analysis
           |where athlete_id = $athleteId
           |order by created_at desc
           |limit 1
           |""".stripMargin
        .query[(Long, String, String, String, DateTime)]
        .map { case (id, fingerprint, basedOn, summary, createdAt) =>
          AthletePerformanceAnalysis(id, fingerprint, basedOn, summary, createdAt)
        }
        .option
        .transactToFuture

    override def byFingerprint(athleteId: Long, fingerprint: String): Future[Option[AthletePerformanceAnalysis]] =
      sql"""select athlete_id, fingerprint, based_on, summary, created_at
           |from athlete_performance_analysis
           |where athlete_id = $athleteId and fingerprint = $fingerprint
           |order by created_at desc
           |limit 1
           |""".stripMargin
        .query[(Long, String, String, String, DateTime)]
        .map { case (id, fp, basedOn, summary, createdAt) =>
          AthletePerformanceAnalysis(id, fp, basedOn, summary, createdAt)
        }
        .option
        .transactToFuture

    override def store(analysis: AthletePerformanceAnalysis): Future[Unit] =
      sql"""insert into athlete_performance_analysis (athlete_id, fingerprint, based_on, summary, created_at)
           |values (${analysis.athleteId}, ${analysis.fingerprint}, ${analysis.basedOn}, ${analysis.summary}, ${analysis.createdAt})
           |on conflict (athlete_id, fingerprint)
           |do update set based_on = ${analysis.basedOn}, summary = ${analysis.summary}, created_at = ${analysis.createdAt}
           |""".stripMargin.update.run.void.transactToFuture
  }

  override def initialize(): Unit = {
    val flyway = Flyway
      .configure()
      .locations(flywayLocation)
      .dataSource(dbUrl, dbUser, dbPassword)
      .load()
    logger.info("running Flyway...")
    flyway.migrate()
  }

  override def destroy(): Unit =
    try dataSource.close()
    finally connectExecutor.shutdown()
}
