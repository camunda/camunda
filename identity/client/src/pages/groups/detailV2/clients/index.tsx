/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import { FC } from "react";
import { Trash2 } from "@camunda/design-system/icons";
import useTranslate from "src/utility/localization";
import { useQuery } from "@tanstack/react-query";
import { useClampPageNumber, usePagination } from "src/utility/api";
import { groupQueries } from "src/utility/api/groups/queries";
import EntityList from "src/components/entityListV2";
import { useEntityModal } from "src/components/modalV2";
import { ErrorInlineNotification } from "src/components/notificationsV2/InlineNotification";
import DeleteModal from "src/pages/groups/detailV2/clients/DeleteModal";
import AssignClientsModal from "src/pages/groups/detailV2/clients/AssignClientsModal";
import TabEmptyState from "src/components/layoutV2/TabEmptyState";
import type { Group } from "@camunda/camunda-api-zod-schemas/8.10";
import { useListPollingReload } from "src/utility/hooks/useListPollingReload";

type ClientsProps = {
  groupId: Group["groupId"];
};

const Clients: FC<ClientsProps> = ({ groupId }) => {
  const { t } = useTranslate("groups");
  const noop = () => {};

  const { pageParams, page, ...paginationCallbacks } = usePagination();
  const {
    data,
    isLoading: loading,
    isSuccess: success,
    isPlaceholderData,
    refetch: reload,
    isFetching,
  } = useQuery({
    ...groupQueries.clients(groupId, pageParams),
    select: (data) => ({
      ...data,
      items: data.items.map((client) => ({ ...client, id: client.clientId })),
    }),
  });

  useClampPageNumber(
    page,
    paginationCallbacks.setPageNumber,
    data?.page?.totalItems,
    isFetching,
  );

  const assignedClients = data && Array.isArray(data.items) ? data.items : [];

  const { startPolling } = useListPollingReload(
    reload,
    assignedClients,
    "clientId",
    data?.page?.totalItems,
  );

  const [assignClient, assignClientModal] = useEntityModal(
    AssignClientsModal,
    noop,
  );
  const openAssignModal = () => assignClient({ groupId });
  const [unassignClient, unassignClientModal] = useEntityModal(
    DeleteModal,
    () => startPolling(-1),
    { groupId },
  );

  if (!loading && !success)
    return (
      <ErrorInlineNotification
        title={t("somethingsWrong")}
        subtitle={t("unableToLoadResource", {
          resourceType: t("client").toLowerCase(),
        })}
        actionButton={{
          label: t("retry"),
          onClick: () => {
            void reload();
          },
        }}
      />
    );

  if (success && !isPlaceholderData && !data?.page?.totalItems)
    return (
      <>
        <TabEmptyState
          childResourceTypeTranslationKey={"client"}
          parentResourceTypeTranslationKey={"group"}
          handleClick={openAssignModal}
          docsLinkPath="/components/admin/client/"
        />
        {assignClientModal}
      </>
    );

  return (
    <>
      <EntityList
        data={assignedClients}
        headers={[{ header: t("clientId"), key: "clientId", isSortable: true }]}
        loading={loading || (isPlaceholderData && !data?.page?.totalItems)}
        addEntityLabel={t("assignClient")}
        onAddEntity={openAssignModal}
        searchPlaceholder={t("searchByClientId")}
        menuItems={[
          {
            label: t("remove"),
            icon: Trash2,
            isDangerous: true,
            onClick: unassignClient,
          },
        ]}
        page={{ ...page, ...data?.page }}
        {...paginationCallbacks}
      />
      {assignClientModal}
      {unassignClientModal}
    </>
  );
};

export default Clients;
